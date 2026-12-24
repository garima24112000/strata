/**
 * LSM-tree storage: write-ahead log, memtables, SSTables. Depends on no other Strata module. Every access to a disk goes
 * through {@link io.github.garima24112000.strata.storage.Directory} and
 * {@link io.github.garima24112000.strata.storage.StorageFile}.
 */
package io.github.garima24112000.strata.storage;
