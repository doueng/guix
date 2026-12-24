"""Shared SQLite C source and compiler flags for binaries embedding //projects/snabb:runtime."""

load("@guix_tools//:paths.bzl", "GUIX_PATHS")

SNABB_SQLITE_CSRCS = ["@guix_tools//:sqlite_src/sqlite3.c"]

SNABB_SQLITE_COPTS = [
    "-I" + GUIX_PATHS["sqlite_src"],
    "-DSQLITE_THREADSAFE=0",
    "-DSQLITE_OMIT_LOAD_EXTENSION",
    "-DSQLITE_DEFAULT_MEMSTATUS=0",
    "-DSQLITE_DQS=0",
    "-DSQLITE_SECURE_DELETE",
    "-DSQLITE_ENABLE_FTS3",
    "-DSQLITE_ENABLE_FTS3_PARENTHESIS",
    "-DSQLITE_ENABLE_FTS4",
    "-DSQLITE_ENABLE_FTS5",
    "-DSQLITE_ENABLE_RTREE",
    "-DSQLITE_ENABLE_MATH_FUNCTIONS",
    "-DSQLITE_ENABLE_COLUMN_METADATA",
    "-DSQLITE_ENABLE_DBSTAT_VTAB",
    "-DSQLITE_ENABLE_PERCENTILE",
    "-DSQLITE_ENABLE_UNLOCK_NOTIFY",
    "-DSQLITE_TEMP_STORE=1",
    "-fno-sanitize=undefined",
]
