/*
 * simvfs.c — Fault-injecting, deterministic in-memory SQLite3 VFS (iVersion 2,
 * full WAL + SHM support) for varv-super DST (Stage 1 of Antithesis-in-a-Box).
 *
 * Every virtual file maintains two buffers:
 *   - dirty_data:   current process view (xWrite / xTruncate target)
 *   - durable_data: last state flushed by xSync
 *
 * On simvfs_crash() (or crash_before_fsync fault during xSync), every file's
 * dirty_data reverts to durable_data and all WAL SHM regions are zeroed, so
 * re-opening the database runs real SQLite WAL recovery against only the frames
 * that actually reached xSync.
 *
 * Determinism guarantees:
 *   - xRandomness uses SplitMix64 (zero /dev/urandom)
 *   - xSleep is a 0ns no-op (zero usleep)
 *   - xCurrentTime / xCurrentTimeInt64 read virtual time set by simvfs_set_time_ms
 */

#include <sqlite3.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define SIMVFS_MAX_FILES 64
#define SIMVFS_MAX_PATH 256
#define SIMVFS_MAX_SHM_REGIONS 64

typedef struct {
    int in_use;
    char path[SIMVFS_MAX_PATH];

    int exists_dirty;
    uint8_t *dirty_data;
    size_t dirty_len;
    size_t dirty_cap;

    int exists_durable;
    uint8_t *durable_data;
    size_t durable_len;
    size_t durable_cap;

    /* WAL shared-memory regions (wiped on simulated crash). */
    uint8_t *shm_regions[SIMVFS_MAX_SHM_REGIONS];
    int shm_region_size;
    int shm_count;
} SimFileSlot;

typedef struct {
    sqlite3_file base;
    SimFileSlot *slot;
    int is_wal;
} SimHandle;

typedef struct {
    int initialized;
    uint64_t rng_state;
    uint32_t enospc_ppm;
    uint32_t busy_ppm;
    uint32_t crash_before_fsync_ppm;
    int64_t now_epoch_ms;
    int crashed;

    int64_t stat_writes;
    int64_t stat_syncs;
    int64_t stat_enospc;
    int64_t stat_busy;
    int64_t stat_crashes;
    int64_t stat_dirty_bytes_dropped;

    SimFileSlot files[SIMVFS_MAX_FILES];
} SimVfsState;

static SimVfsState g_sim;

static uint64_t next_u64(void) {
    g_sim.rng_state += 0x9e3779b97f4a7c15ULL;
    uint64_t z = g_sim.rng_state;
    z = (z ^ (z >> 30)) * 0xbf58476d1ce4e5b9ULL;
    z = (z ^ (z >> 27)) * 0x94d049bb133111ebULL;
    return z ^ (z >> 31);
}

static int chance_ppm(uint32_t ppm) {
    if (ppm == 0) return 0;
    if (ppm >= 1000000U) return 1;
    return (uint32_t)(next_u64() % 1000000ULL) < ppm;
}

static int ensure_cap(uint8_t **buf, size_t *cap, size_t need) {
    if (need <= *cap) return 1;
    size_t next = *cap ? *cap : 4096;
    while (next < need) next *= 2;
    uint8_t *p = (uint8_t *)realloc(*buf, next);
    if (!p) return 0;
    memset(p + *cap, 0, next - *cap);
    *buf = p;
    *cap = next;
    return 1;
}

static void free_shm(SimFileSlot *slot) {
    for (int i = 0; i < SIMVFS_MAX_SHM_REGIONS; i++) {
        if (slot->shm_regions[i]) {
            free(slot->shm_regions[i]);
            slot->shm_regions[i] = NULL;
        }
    }
    slot->shm_region_size = 0;
    slot->shm_count = 0;
}

static SimFileSlot *find_slot(const char *path) {
    for (int i = 0; i < SIMVFS_MAX_FILES; i++) {
        if (g_sim.files[i].in_use && strcmp(g_sim.files[i].path, path) == 0) {
            return &g_sim.files[i];
        }
    }
    return NULL;
}

static SimFileSlot *get_or_create_slot(const char *path) {
    SimFileSlot *s = find_slot(path);
    if (s) return s;
    for (int i = 0; i < SIMVFS_MAX_FILES; i++) {
        if (!g_sim.files[i].in_use) {
            s = &g_sim.files[i];
            memset(s, 0, sizeof(*s));
            s->in_use = 1;
            strncpy(s->path, path, SIMVFS_MAX_PATH - 1);
            s->path[SIMVFS_MAX_PATH - 1] = '\0';
            return s;
        }
    }
    return NULL;
}

/* ---- sqlite3_io_methods ---- */

static int sim_close(sqlite3_file *pFile) {
    (void)pFile;
    return SQLITE_OK;
}

static int sim_read(sqlite3_file *pFile, void *zBuf, int iAmt, sqlite3_int64 iOfst) {
    SimHandle *h = (SimHandle *)pFile;
    SimFileSlot *s = h->slot;
    if (iOfst < 0 || iAmt < 0) return SQLITE_IOERR_READ;
    size_t off = (size_t)iOfst;
    size_t amt = (size_t)iAmt;
    if (!s->exists_dirty || off >= s->dirty_len) {
        memset(zBuf, 0, amt);
        return SQLITE_IOERR_SHORT_READ;
    }
    size_t avail = s->dirty_len - off;
    if (avail >= amt) {
        memcpy(zBuf, s->dirty_data + off, amt);
        return SQLITE_OK;
    }
    memcpy(zBuf, s->dirty_data + off, avail);
    memset((uint8_t *)zBuf + avail, 0, amt - avail);
    return SQLITE_IOERR_SHORT_READ;
}

static int sim_write(sqlite3_file *pFile, const void *zBuf, int iAmt, sqlite3_int64 iOfst) {
    SimHandle *h = (SimHandle *)pFile;
    SimFileSlot *s = h->slot;
    if (iOfst < 0 || iAmt < 0) return SQLITE_IOERR_WRITE;
    if (g_sim.crashed) return SQLITE_IOERR_WRITE;

    g_sim.stat_writes++;
    if (chance_ppm(g_sim.enospc_ppm)) {
        g_sim.stat_enospc++;
        return SQLITE_FULL;
    }
    if (chance_ppm(g_sim.busy_ppm)) {
        g_sim.stat_busy++;
        return SQLITE_BUSY;
    }

    size_t off = (size_t)iOfst;
    size_t amt = (size_t)iAmt;
    size_t end = off + amt;
    if (!ensure_cap(&s->dirty_data, &s->dirty_cap, end)) {
        return SQLITE_NOMEM;
    }
    if (off > s->dirty_len) {
        memset(s->dirty_data + s->dirty_len, 0, off - s->dirty_len);
    }
    if (amt > 0) {
        memcpy(s->dirty_data + off, zBuf, amt);
    }
    if (end > s->dirty_len) {
        s->dirty_len = end;
    }
    s->exists_dirty = 1;
    return SQLITE_OK;
}

static int sim_truncate(sqlite3_file *pFile, sqlite3_int64 size) {
    SimHandle *h = (SimHandle *)pFile;
    SimFileSlot *s = h->slot;
    if (size < 0) return SQLITE_IOERR_TRUNCATE;
    if (g_sim.crashed) return SQLITE_IOERR_TRUNCATE;
    if ((size_t)size < s->dirty_len) {
        s->dirty_len = (size_t)size;
    }
    return SQLITE_OK;
}

static int sim_sync(sqlite3_file *pFile, int flags) {
    (void)flags;
    SimHandle *h = (SimHandle *)pFile;
    SimFileSlot *s = h->slot;
    if (g_sim.crashed) return SQLITE_IOERR_FSYNC;

    g_sim.stat_syncs++;
    if (chance_ppm(g_sim.crash_before_fsync_ppm)) {
        g_sim.stat_crashes++;
        g_sim.crashed = 1;
        /* Leave durable_data unchanged — unsynced dirty_data is lost on crash. */
        return SQLITE_IOERR_FSYNC;
    }

    if (s->exists_dirty) {
        if (s->dirty_len > 0) {
            if (!ensure_cap(&s->durable_data, &s->durable_cap, s->dirty_len)) {
                return SQLITE_NOMEM;
            }
            memcpy(s->durable_data, s->dirty_data, s->dirty_len);
        }
        s->durable_len = s->dirty_len;
        s->exists_durable = 1;
    } else {
        s->durable_len = 0;
        s->exists_durable = 0;
    }
    return SQLITE_OK;
}

static int sim_file_size(sqlite3_file *pFile, sqlite3_int64 *pSize) {
    SimHandle *h = (SimHandle *)pFile;
    *pSize = h->slot->exists_dirty ? (sqlite3_int64)h->slot->dirty_len : 0;
    return SQLITE_OK;
}

static int sim_lock(sqlite3_file *pFile, int eLock) {
    (void)pFile;
    if (eLock >= SQLITE_LOCK_RESERVED && chance_ppm(g_sim.busy_ppm)) {
        g_sim.stat_busy++;
        return SQLITE_BUSY;
    }
    return SQLITE_OK;
}

static int sim_unlock(sqlite3_file *pFile, int eLock) {
    (void)pFile;
    (void)eLock;
    return SQLITE_OK;
}

static int sim_check_reserved_lock(sqlite3_file *pFile, int *pResOut) {
    (void)pFile;
    *pResOut = 0;
    return SQLITE_OK;
}

static int sim_file_control(sqlite3_file *pFile, int op, void *pArg) {
    (void)pFile;
    switch (op) {
        case SQLITE_FCNTL_SIZE_HINT:
        case SQLITE_FCNTL_CHUNK_SIZE:
        case SQLITE_FCNTL_SYNC:
        case SQLITE_FCNTL_COMMIT_PHASETWO:
            return SQLITE_OK;
        case SQLITE_FCNTL_HAS_MOVED:
            *(int *)pArg = 0;
            return SQLITE_OK;
        default:
            return SQLITE_NOTFOUND;
    }
}

static int sim_sector_size(sqlite3_file *pFile) {
    (void)pFile;
    return 4096;
}

static int sim_device_characteristics(sqlite3_file *pFile) {
    (void)pFile;
    return 0;
}

static int sim_shm_map(sqlite3_file *pFile, int iPg, int pgsz, int isWrite, void volatile **pp) {
    SimHandle *h = (SimHandle *)pFile;
    SimFileSlot *s = h->slot;
    *pp = NULL;
    if (iPg < 0 || iPg >= SIMVFS_MAX_SHM_REGIONS || pgsz <= 0) {
        return SQLITE_IOERR_SHMMAP;
    }
    if (!s->shm_regions[iPg]) {
        if (!isWrite) {
            return SQLITE_OK;
        }
        uint8_t *mem = (uint8_t *)calloc(1, (size_t)pgsz);
        if (!mem) return SQLITE_NOMEM;
        s->shm_regions[iPg] = mem;
        s->shm_region_size = pgsz;
        if (iPg + 1 > s->shm_count) s->shm_count = iPg + 1;
    }
    *pp = s->shm_regions[iPg];
    return SQLITE_OK;
}

static int sim_shm_lock(sqlite3_file *pFile, int offset, int n, int flags) {
    (void)pFile;
    (void)offset;
    (void)n;
    (void)flags;
    return SQLITE_OK;
}

static void sim_shm_barrier(sqlite3_file *pFile) {
    (void)pFile;
}

static int sim_shm_unmap(sqlite3_file *pFile, int deleteFlag) {
    SimHandle *h = (SimHandle *)pFile;
    if (deleteFlag) {
        free_shm(h->slot);
    }
    return SQLITE_OK;
}

static const sqlite3_io_methods g_io_methods = {
    2, /* iVersion 2 for WAL SHM */
    sim_close,
    sim_read,
    sim_write,
    sim_truncate,
    sim_sync,
    sim_file_size,
    sim_lock,
    sim_unlock,
    sim_check_reserved_lock,
    sim_file_control,
    sim_sector_size,
    sim_device_characteristics,
    sim_shm_map,
    sim_shm_lock,
    sim_shm_barrier,
    sim_shm_unmap,
    NULL,
    NULL
};

/* ---- sqlite3_vfs ---- */

static int sim_open(sqlite3_vfs *pVfs, const char *zName, sqlite3_file *pFile, int flags, int *pOutFlags) {
    (void)pVfs;
    static int anon_counter = 0;
    char anon_buf[64];
    const char *name = zName;
    if (!name || name[0] == '\0') {
        anon_counter++;
        int n = 0;
        const char *pfx = "/anon-";
        while (pfx[n]) { anon_buf[n] = pfx[n]; n++; }
        int v = anon_counter;
        char tmp[16];
        int t = 0;
        while (v > 0 && t < 15) { tmp[t++] = (char)('0' + (v % 10)); v /= 10; }
        while (t > 0) anon_buf[n++] = tmp[--t];
        anon_buf[n] = '\0';
        name = anon_buf;
    }

    SimFileSlot *slot = find_slot(name);
    if (!slot) {
        if (!(flags & SQLITE_OPEN_CREATE)) {
            return SQLITE_CANTOPEN;
        }
        slot = get_or_create_slot(name);
        if (!slot) return SQLITE_CANTOPEN;
    }
    if (!slot->exists_dirty && (flags & SQLITE_OPEN_CREATE)) {
        slot->exists_dirty = 1;
        slot->dirty_len = 0;
    } else if (!slot->exists_dirty) {
        return SQLITE_CANTOPEN;
    }

    SimHandle *h = (SimHandle *)pFile;
    memset(h, 0, sizeof(*h));
    h->base.pMethods = &g_io_methods;
    h->slot = slot;
    h->is_wal = (flags & SQLITE_OPEN_WAL) != 0;
    if (pOutFlags) *pOutFlags = flags;
    return SQLITE_OK;
}

static int sim_delete(sqlite3_vfs *pVfs, const char *zName, int syncDir) {
    (void)pVfs;
    (void)syncDir;
    if (g_sim.crashed) return SQLITE_IOERR_DELETE;
    SimFileSlot *s = find_slot(zName);
    if (!s || !s->exists_dirty) return SQLITE_IOERR_DELETE_NOENT;
    s->exists_dirty = 0;
    s->dirty_len = 0;
    free_shm(s);
    s->exists_durable = 0;
    s->durable_len = 0;
    return SQLITE_OK;
}

static int sim_access(sqlite3_vfs *pVfs, const char *zName, int flags, int *pResOut) {
    (void)pVfs;
    (void)flags;
    SimFileSlot *s = find_slot(zName);
    *pResOut = (s && s->exists_dirty) ? 1 : 0;
    return SQLITE_OK;
}

static int sim_full_pathname(sqlite3_vfs *pVfs, const char *zName, int nOut, char *zOut) {
    (void)pVfs;
    if (!zName || nOut <= 1) return SQLITE_CANTOPEN;
    if (zName[0] == '/') {
        strncpy(zOut, zName, (size_t)nOut - 1);
        zOut[nOut - 1] = '\0';
    } else {
        zOut[0] = '/';
        strncpy(zOut + 1, zName, (size_t)nOut - 2);
        zOut[nOut - 1] = '\0';
    }
    return SQLITE_OK;
}

static int sim_randomness(sqlite3_vfs *pVfs, int nByte, char *zOut) {
    (void)pVfs;
    int i = 0;
    while (i < nByte) {
        uint64_t v = next_u64();
        for (int b = 0; b < 8 && i < nByte; b++, i++) {
            zOut[i] = (char)(v & 0xff);
            v >>= 8;
        }
    }
    return nByte;
}

static int sim_sleep(sqlite3_vfs *pVfs, int microseconds) {
    (void)pVfs;
    return microseconds;
}

static int sim_current_time_int64(sqlite3_vfs *pVfs, sqlite3_int64 *piNow) {
    (void)pVfs;
    /* Julian day epoch offset in ms: 2440587.5 * 86400000 = 210866760000000 */
    *piNow = 210866760000000LL + g_sim.now_epoch_ms;
    return SQLITE_OK;
}

static int sim_current_time(sqlite3_vfs *pVfs, double *prNow) {
    sqlite3_int64 ms = 0;
    sim_current_time_int64(pVfs, &ms);
    *prNow = (double)ms / 86400000.0;
    return SQLITE_OK;
}

static int sim_get_last_error(sqlite3_vfs *pVfs, int nBuf, char *zBuf) {
    (void)pVfs;
    if (nBuf > 0 && zBuf) zBuf[0] = '\0';
    return 0;
}

static sqlite3_vfs g_vfs = {
    2,                      /* iVersion */
    (int)sizeof(SimHandle), /* szOsFile */
    SIMVFS_MAX_PATH,        /* mxPathname */
    NULL,                   /* pNext */
    "simvfs",               /* zName */
    NULL,                   /* pAppData */
    sim_open,
    sim_delete,
    sim_access,
    sim_full_pathname,
    NULL,                   /* xDlOpen */
    NULL,                   /* xDlError */
    NULL,                   /* xDlSym */
    NULL,                   /* xDlClose */
    sim_randomness,
    sim_sleep,
    sim_current_time,
    sim_get_last_error,
    sim_current_time_int64,
    NULL,                   /* xSetSystemCall */
    NULL,                   /* xGetSystemCall */
    NULL                    /* xNextSystemCall */
};

/* ---- Public FFI control API ---- */

int simvfs_init(void) {
    if (!g_sim.initialized) {
        memset(&g_sim, 0, sizeof(g_sim));
        g_sim.rng_state = 1;
        g_sim.now_epoch_ms = 1765843200000LL;
        int rc = sqlite3_vfs_register(&g_vfs, 0);
        if (rc != SQLITE_OK) return rc;
        g_sim.initialized = 1;
    }
    return SQLITE_OK;
}

void simvfs_reset_all(void) {
    for (int i = 0; i < SIMVFS_MAX_FILES; i++) {
        SimFileSlot *s = &g_sim.files[i];
        free(s->dirty_data);
        free(s->durable_data);
        free_shm(s);
        memset(s, 0, sizeof(*s));
    }
    g_sim.crashed = 0;
    g_sim.stat_writes = 0;
    g_sim.stat_syncs = 0;
    g_sim.stat_enospc = 0;
    g_sim.stat_busy = 0;
    g_sim.stat_crashes = 0;
    g_sim.stat_dirty_bytes_dropped = 0;
}

void simvfs_configure(uint64_t seed, uint32_t enospc_ppm, uint32_t busy_ppm, uint32_t crash_before_fsync_ppm) {
    g_sim.rng_state = seed;
    g_sim.enospc_ppm = enospc_ppm;
    g_sim.busy_ppm = busy_ppm;
    g_sim.crash_before_fsync_ppm = crash_before_fsync_ppm;
    g_sim.crashed = 0;
}

void simvfs_clear_faults(void) {
    g_sim.enospc_ppm = 0;
    g_sim.busy_ppm = 0;
    g_sim.crash_before_fsync_ppm = 0;
    g_sim.crashed = 0;
}

void simvfs_set_time_ms(int64_t epoch_ms) {
    g_sim.now_epoch_ms = epoch_ms;
}

/*
 * Simulate SIGKILL / power loss:
 * Discard every unsynced dirty write across all files (reverting dirty_data
 * back to durable_data) and wipe WAL SHM regions so SQLite performs genuine
 * WAL recovery from durable frames on the next open.
 */
void simvfs_crash(void) {
    for (int i = 0; i < SIMVFS_MAX_FILES; i++) {
        SimFileSlot *s = &g_sim.files[i];
        if (!s->in_use) continue;
        free_shm(s);
        if (s->exists_dirty && !s->exists_durable) {
            g_sim.stat_dirty_bytes_dropped += (int64_t)s->dirty_len;
            s->exists_dirty = 0;
            s->dirty_len = 0;
        } else if (s->exists_durable) {
            if (s->dirty_len > s->durable_len) {
                g_sim.stat_dirty_bytes_dropped += (int64_t)(s->dirty_len - s->durable_len);
            }
            if (s->durable_len > 0 && ensure_cap(&s->dirty_data, &s->dirty_cap, s->durable_len)) {
                memcpy(s->dirty_data, s->durable_data, s->durable_len);
            }
            s->dirty_len = s->durable_len;
            s->exists_dirty = 1;
        }
    }
    g_sim.crashed = 0;
}

int64_t simvfs_stat(int which) {
    switch (which) {
        case 0: return g_sim.stat_writes;
        case 1: return g_sim.stat_syncs;
        case 2: return g_sim.stat_enospc;
        case 3: return g_sim.stat_busy;
        case 4: return g_sim.stat_crashes;
        case 5: return g_sim.stat_dirty_bytes_dropped;
        case 6: return g_sim.crashed;
        default: return -1;
    }
}
