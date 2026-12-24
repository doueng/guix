load("@rules_cc//cc:defs.bzl", "cc_library")

package(default_visibility = ["//visibility:public"])

exports_files([
    "sqlite3.c",
    "sqlite3.h",
])

# Compiled once by hermetic-llvm (LLVM 22.1.8) so it shares the exact LLVM
# backend with Zig and participates in cross-language ThinLTO and FDO.
cc_library(
    name = "sqlite3",
    srcs = ["sqlite3.c"],
    hdrs = ["sqlite3.h"],
    copts = [
        # Optimized in every mode: nothing here steps through SQLite, and debug
        # test suites spend real time in it.
        "-O2",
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
        "-Wno-unused-but-set-variable",
    ],
    includes = ["."],
    linkstatic = True,
)
