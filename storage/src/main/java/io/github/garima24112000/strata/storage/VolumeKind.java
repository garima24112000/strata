package io.github.garima24112000.strata.storage;

import java.util.Locale;
import java.util.Set;

/**
 * Whether a volume can be trusted with a log, judged by the name of its file system. If a sync of the drive fails on a
 * network volume, the JDK on macOS quietly tries a weaker one and returns that result, so network volumes are refused
 * (ADR-004, section 3).
 */
enum VolumeKind {
    LOCAL,
    NETWORK,
    UNKNOWN;

    private static final Set<String> LOCAL_TYPES =
            Set.of("apfs", "hfs", "ext2", "ext3", "ext4", "ext2/ext3", "xfs", "btrfs", "zfs", "f2fs", "overlay");
    private static final Set<String> NETWORK_TYPES =
            Set.of("nfs", "nfs4", "smbfs", "smb2", "smb3", "cifs", "webdav", "afpfs", "ftp", "autofs", "ncpfs", "afs",
                    "ceph", "fuse.ceph", "fuse.sshfs", "fuse.glusterfs", "glusterfs", "lustre", "9p");

    static VolumeKind of(String type) {
        String name = type.toLowerCase(Locale.ROOT);
        if (NETWORK_TYPES.contains(name)) {
            return NETWORK;
        }
        return LOCAL_TYPES.contains(name) ? LOCAL : UNKNOWN;
    }
}
