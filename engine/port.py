#!/usr/bin/env python3
"""Makes the Linux engine and its glibc start inside an Android app.

  port.py interp  IN OUT NAME     use loader NAME, looked up in the working directory
  port.py quiet   IN OUT          no system calls Android refuses before the shim is loaded
  port.py loader  IN OUT          the same for the loader itself, which also reads its list of
                                  libraries from ld.so.preload in the working directory

Android has no /lib/ld-linux*, an app cannot create one, and its own directory changes with
every install. A relative loader name is found through the working directory instead.

glibc registers robust lists and restartable sequences, and probes clone3, before a handler
for refused calls can exist (or while signals are blocked). Those calls are replaced by the
error glibc already handles. Everything later is caught by shim.c.

The engine starts some of its workers without an environment, so LD_LIBRARY_PATH and
LD_PRELOAD would not reach them. The loader's list of libraries to load first does: it names
the shim and the C library, and nothing is left to be searched for.

A process that posix_spawn is preparing has no handlers either, and calls dup2, which only
64-bit x86 has: there it becomes dup3."""
import struct
import sys

X86, ARM = 62, 183
# number: whether the caller insists on ENOSYS
QUIET = {X86: {273: False, 334: False, 435: True}, ARM: {99: False, 293: False, 435: True}}


def segments(b):
    off, = struct.unpack_from('<Q', b, 32)
    size, count = struct.unpack_from('<HH', b, 54)
    for i in range(count):
        at = off + i * size
        kind, flags, offset, vaddr, _, filesz, memsz, _ = struct.unpack_from('<IIQQQQQQ', b, at)
        yield at, kind, flags, offset, vaddr, filesz


def interp(b, name):
    for at, kind, _, offset, _, filesz in segments(b):
        if kind == 3:
            new = name.encode() + b'\0'
            if len(new) > filesz:
                raise SystemExit('loader name is too long')
            b[offset:offset + filesz] = new.ljust(filesz, b'\0')
            struct.pack_into('<Q', b, at + 32, len(new))
            struct.pack_into('<Q', b, at + 40, len(new))
            return
    raise SystemExit('no loader segment')


DUP2 = b'\xf3\x0f\x1e\xfa\xb8\x21\0\0\0\x0f\x05'          # endbr64; mov $33,%eax; syscall
DUP3 = b'\x31\xd2\xb8\x24\x01\0\0\x66\x90\x0f\x05'          # xor %edx,%edx; mov $292,%eax; nop; syscall


PRELOAD = b'/etc/ld.so.preload\0'
ACCESS = b'\xf3\x0f\x1e\xfa\xb8\x15\0\0\0\x0f\x05'        # endbr64; mov $21,%eax; syscall


def loader(b):
    at = b.find(PRELOAD)
    if at < 0 or b.find(PRELOAD, at + 1) >= 0:
        raise SystemExit('no single list of libraries to preload')
    b[at:at + len(PRELOAD)] = b'ld.so.preload'.ljust(len(PRELOAD), b'\0')
    # It asks whether the list may be read, with a call only 64-bit x86 has. It may.
    if (at := b.find(ACCESS)) >= 0:
        b[at + 4:at + 11] = b'\x31\xc0\x0f\x1f\x44\0\0'       # xor %eax,%eax; nop


def quiet(b):
    machine, = struct.unpack_from('<H', b, 18)
    done = {}
    if machine == X86 and (at := b.find(DUP2)) >= 0:
        b[at:at + len(DUP2)] = DUP3
        done['dup2'] = 1
    for _, kind, flags, offset, _, filesz in segments(b):
        if kind != 1 or not flags & 1:
            continue
        for number, strict in QUIET[machine].items():
            if machine == X86:
                want, at = b'\xb8' + struct.pack('<I', number), offset
                while (at := b.find(want, at, offset + filesz)) >= 0:
                    gap = b.find(b'\x0f\x05', at + 5, at + 5 + 24)
                    if gap == at + 5:
                        b[at:at + 7] = b'\x48\xc7\xc0' + struct.pack('<i', -38)  # mov $-ENOSYS,%rax
                    elif gap > 0 and not strict:
                        b[at:at + 5] = b'\x48\x83\xc8\xff\x90'  # or $-1,%rax
                        b[gap:gap + 2] = b'\x90\x90'
                    elif gap > 0:
                        raise SystemExit(f'call {number} at {at:#x} has an unknown shape')
                    if gap > 0:
                        done[number] = done.get(number, 0) + 1
                    at += 5
            else:
                want = struct.pack('<I', 0xD2800008 | number << 5)  # mov x8, #number
                for at in range(offset, offset + filesz - 4, 4):
                    if b[at:at + 4] != want:
                        continue
                    for svc in range(at + 4, at + 4 * 16, 4):
                        if b[svc:svc + 4] == b'\x01\x00\x00\xd4':
                            b[svc:svc + 4] = struct.pack('<I', 0x92800000 | 37 << 5)  # mov x0, #-ENOSYS
                            done[number] = done.get(number, 0) + 1
                            break
    return done


def main():
    if len(sys.argv) < 4 or sys.argv[1] not in ('interp', 'quiet', 'loader'):
        raise SystemExit(__doc__)
    b = bytearray(open(sys.argv[2], 'rb').read())
    if b[:5] != b'\x7fELF\x02':
        raise SystemExit('not a 64-bit ELF file')
    if sys.argv[1] == 'interp':
        interp(b, sys.argv[4])
    else:
        if sys.argv[1] == 'loader':
            loader(b)
        print(sys.argv[2], 'replaced', quiet(b) or 'nothing')
    open(sys.argv[3], 'wb').write(b)


main()
