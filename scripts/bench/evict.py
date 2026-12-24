"""Drops files from the system's file cache, without sudo: python3 -I evict.py [--look] FILE...

Maps each file and calls msync(MS_INVALIDATE), as the tool vmtouch does on macOS, then asks mincore how much is still in memory.
Prints that share before and after; the last line is the share after, in percent. With --look it only asks. Exit code 1 if more
than 1% stays after dropping.
"""
import ctypes
import mmap
import os
import sys

libc = ctypes.CDLL(None, use_errno=True)
libc.mmap.restype = ctypes.c_void_p
libc.mmap.argtypes = [ctypes.c_void_p, ctypes.c_size_t, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_longlong]
libc.msync.argtypes = [ctypes.c_void_p, ctypes.c_size_t, ctypes.c_int]
libc.mincore.argtypes = [ctypes.c_void_p, ctypes.c_size_t, ctypes.c_char_p]
libc.munmap.argtypes = [ctypes.c_void_p, ctypes.c_size_t]
MS_INVALIDATE = 0x2
PAGE = mmap.PAGESIZE


def check(result, what):
    if result == -1 or result == ctypes.c_void_p(-1).value:
        raise OSError(ctypes.get_errno(), f"{what}: {os.strerror(ctypes.get_errno())}")
    return result


def resident(address, size):
    pages = (size + PAGE - 1) // PAGE
    found = ctypes.create_string_buffer(pages)
    check(libc.mincore(address, size, found), "mincore")
    return sum(1 for b in found.raw if b & 1), pages


def main(args):
    look = args[0] == "--look"
    before = after = total = 0
    for name in args[1:] if look else args:
        size = os.path.getsize(name)
        if size == 0:
            continue
        fd = os.open(name, os.O_RDONLY)
        address = check(libc.mmap(None, size, mmap.PROT_READ, mmap.MAP_SHARED, fd, 0), "mmap")
        try:
            in_memory, pages = resident(address, size)
            before += in_memory
            total += pages
            if not look:
                check(libc.msync(address, size, MS_INVALIDATE), "msync")
                in_memory, _ = resident(address, size)
            after += in_memory
        finally:
            libc.munmap(address, size)
            os.close(fd)
    print(f"{total} pages of {PAGE} bytes; in memory before: {100 * before / total:.1f}%")
    print(f"{100 * after / total:.1f}")
    return 0 if look or after <= total / 100 else 1


sys.exit(main(sys.argv[1:]))
