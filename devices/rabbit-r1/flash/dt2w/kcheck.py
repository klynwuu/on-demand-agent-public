#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-2.0
"""Checks for r1_dt2w against the R1's own kernel, read from Rabbit's boot.img.

  kcheck.py symvers BOOT_IMG             print the kernel's Module.symvers (every export and CRC)
  kcheck.py code BOOT_IMG R1_DT2W_C      the code tables in r1_dt2w.c equal the kernel's code
  kcheck.py ko KO SYMVERS [BOOT_IMG]     the module will be accepted by that kernel

The kernel is 4.19 arm64 without KALLSYMS_BASE_RELATIVE and with PREL32 export tables; the
parsers below assume exactly that and stop on anything else.
"""
import re
import struct
import sys
import zlib

TEXT = 0xffffff8008080000          # _text with 39-bit VA and 4 KiB pages (KASLR off)
VERMAGIC = 'vermagic=4.19.191-g6d50255ed13e SMP preempt mod_unload modversions aarch64'
THIS_MODULE_SIZE = 0x3c0           # sizeof(struct module), as in the R1's own vendor modules


def kernel_image(boot_img):
    d = open(boot_img, 'rb').read()
    if d[:8] != b'ANDROID!':
        sys.exit('not an Android boot image')
    ksize, = struct.unpack_from('<I', d, 8)
    page, ver = struct.unpack_from('<II', d, 36)
    off = 4096 if ver >= 3 else page
    k = d[off:off + ksize]
    return zlib.decompressobj(16 + zlib.MAX_WBITS).decompress(k) if k[:2] == b'\x1f\x8b' else k


class Image:
    def __init__(self, img):
        self.d = img

    def u32(self, o): return struct.unpack_from('<I', self.d, o)[0]
    def s32(self, o): return struct.unpack_from('<i', self.d, o)[0]
    def u64(self, o): return struct.unpack_from('<Q', self.d, o)[0]

    def kallsyms(self):
        """{name: address} for text symbols, from the compressed kallsyms tables."""
        d = self.d
        found = []
        o = 0
        while True:  # kallsyms_token_index: 256 increasing u16, tokens of 1+ chars before it
            o = d.find(b'\x00\x00', o)
            if o < 0:
                break
            if o % 8 == 0 and o + 512 <= len(d):
                idx = struct.unpack_from('<256H', d, o)
                if idx[0] == 0 and all(2 <= idx[i + 1] - idx[i] < 64 for i in range(255)):
                    z = o - 1
                    while d[z] == 0:
                        z -= 1
                    tt = d.rfind(b'\x00', 0, z) + 1 - idx[255]
                    if tt >= 0 and o - z < 4096 and all(
                            d[tt + idx[i + 1] - 1] == 0 and 0 not in d[tt + idx[i]:tt + idx[i + 1] - 1]
                            for i in range(255)):
                        found.append((o, tt, idx))
            o += 2
        if len(found) != 1:
            sys.exit('kallsyms token table not found')
        _, tt, idx = found[0]
        tokens = [d[tt + i:d.find(b'\x00', tt + i)].decode('latin1') for i in idx]
        p = tt
        while self.u64(p - 8) == 0:
            p -= 8
        markers, q = [], p - 8
        while True:  # kallsyms_markers: u64, the first is 0
            markers.append(self.u64(q))
            if markers[-1] == 0:
                break
            q -= 8
        markers.reverse()
        mk = q
        for q in range(mk - 8, max(0, mk - (64 << 20)), -8):  # kallsyms_num_syms, then names
            num = self.u64(q)
            if not (len(markers) - 1) * 256 < num <= len(markers) * 256:
                continue
            ns = q + 8
            while d[ns] == 0 and ns - q < 4096:
                ns += 1
            o2, ok = ns, True
            for i in range(num):
                if i % 256 == 0 and markers[i // 256] != o2 - ns:
                    ok = False
                    break
                o2 += 1 + d[o2]
            if ok and not any(d[o2:mk]):
                break
        else:
            sys.exit('kallsyms_num_syms not found')
        end = q
        while self.u32(end - 4) == 0:
            end -= 4
        end = (end + 7) & ~7
        addrs = struct.unpack_from('<%dQ' % num, d, end - 8 * num)  # kallsyms_addresses
        syms, o2 = {}, ns
        for i in range(num):
            n = d[o2]
            s = ''.join(tokens[b] for b in d[o2 + 1:o2 + 1 + n])
            o2 += 1 + n
            if s[0] in 'tT':
                syms.setdefault(s[1:], addrs[i])
        return syms

    def exports(self):
        """[(name, crc, kind, address)] from __ksymtab(_gpl) and __kcrctab(_gpl)."""
        d = self.d
        k = d.find(b'\x00register_kprobe\x00') + 1
        ident = re.compile(rb'[A-Za-z0-9_.$]')
        lo = k
        while ident.match(d[lo - 1:lo]) or (d[lo - 1] == 0 and d[lo - 2] != 0):
            lo -= 1
        hi = k
        while ident.match(d[hi:hi + 1]) or (d[hi] == 0 and d[hi + 1] != 0):
            hi += 1
        starts = {lo} | {lo + m.end() for m in re.finditer(rb'\x00', d[lo:hi])}

        def name(p):
            t = p + 4 + self.s32(p + 4)
            return d[t:d.find(b'\x00', t)].decode()
        hits = [p for p in range(0, lo, 4) if p + 4 + self.s32(p + 4) in starts]
        runs = []
        for p in hits:
            if runs and p == runs[-1][1] + 8:
                runs[-1][1] = p
            else:
                runs.append([p, p])
        runs = [r for r in runs if r[1] - r[0] > 400]
        if len(runs) != 1:
            sys.exit('__ksymtab not found')
        r0, r1 = runs[0]
        names = [name(p) for p in range(r0, r1 + 8, 8)]
        breaks = [i for i in range(len(names) - 1) if names[i] >= names[i + 1]]
        if len(breaks) != 1:
            sys.exit('__ksymtab_gpl not found')
        n = breaks[0] + 1
        crc0 = r1 + 8
        if any(d[crc0 + 4 * len(names):lo]):
            sys.exit('__kcrctab not where expected')
        out = []
        for i, nm in enumerate(names):
            p = r0 + 8 * i
            out.append((nm, self.u32(crc0 + 4 * i), 'EXPORT_SYMBOL' if i < n else 'EXPORT_SYMBOL_GPL',
                        TEXT + p + self.s32(p)))
        return out

    def code(self, addr, nbytes):
        o = addr - TEXT
        return list(struct.unpack_from('<%dI' % (nbytes // 4), self.d, o))


def elf_sections(d):
    shoff, = struct.unpack_from('<Q', d, 0x28)
    shentsize, shnum, shstrndx = struct.unpack_from('<HHH', d, 0x3a)
    secs = [list(struct.unpack_from('<IIQQQQIIQQ', d, shoff + i * shentsize)) for i in range(shnum)]
    so = secs[shstrndx][4]
    return [(d[so + s[0]:d.find(b'\0', so + s[0])].decode(), s) for s in secs]


def load_symvers(path):
    out = {}
    for line in open(path):
        f = line.rstrip('\n').split('\t')
        out[f[1]] = int(f[0], 16)
    return out


def cmd_symvers(boot_img):
    for nm, crc, kind, _ in Image(kernel_image(boot_img)).exports():
        print('0x%08x\t%s\tvmlinux\t%s' % (crc, nm, kind))


def cmd_code(boot_img, c_file):
    img = Image(kernel_image(boot_img))
    syms = img.kallsyms()
    # kallsyms holds absolute addresses, the export table file offsets: they agree only if TEXT is right
    exp = {nm: a for nm, _, _, a in img.exports()}
    if any(syms[s] != exp[s] for s in ('disable_irq', 'enable_irq', 'input_event', 'printk')):
        sys.exit('kallsyms and export table disagree: wrong load address')
    src = open(c_file).read()
    order = sorted(syms.values())
    bad = 0
    for fn in ('hyn_suspend', 'hyn_resume'):
        m = re.search(r'static const u32 %s_code\[\] = \{([^}]*)\}' % fn, src)
        want = [int(x, 16) for x in re.findall(r'0x[0-9a-f]+', m.group(1))]
        a = syms[fn]
        size = min(v for v in order if v > a) - a
        have = img.code(a, size)
        same = have == want
        print('%s at %x, %d bytes: %s' % (fn, a, size, 'same as r1_dt2w.c' if same else 'DIFFERENT'))
        bad += not same
    for off, target in ((0x3c, 'disable_irq'), (0x4c, 'hyn_enter_deep_sleep'), (0x24, 'hyn_esd_suspend')):
        w = img.code(syms['hyn_suspend'] + off, 4)[0]
        imm = w & 0x3ffffff
        dest = syms['hyn_suspend'] + off + ((imm - (1 << 26) if imm >> 25 else imm) << 2)
        ok = w >> 26 == 0x25 and dest == syms[target]
        print('hyn_suspend+0x%x: bl %s: %s' % (off, target, 'yes' if ok else 'NO'))
        bad += not ok
    sys.exit(1 if bad else 0)


def cmd_ko(ko, symvers_path, boot_img=None):
    d = open(ko, 'rb').read()
    secs = elf_sections(d)
    by = {n: s for n, s in secs}
    bad = []
    symvers = load_symvers(symvers_path)
    if boot_img:  # the CRC file must agree with the kernel itself
        real = {nm: crc for nm, crc, _, _ in Image(kernel_image(boot_img)).exports()}
        diff = [nm for nm, crc in symvers.items() if real.get(nm) != crc]
        if diff:
            bad.append('Module.symvers differs from the kernel: %s' % diff)
        else:
            print('Module.symvers: all %d CRCs equal the kernel\'s' % len(symvers))
    mi = by['.modinfo']
    info = d[mi[4]:mi[4] + mi[5]].split(b'\0')
    if VERMAGIC.encode() not in info:
        bad.append('vermagic: %s' % [x for x in info if x.startswith(b'vermagic')])
    tm = by.get('.gnu.linkonce.this_module')
    if not tm or tm[5] != THIS_MODULE_SIZE:
        bad.append('struct module size %s' % (hex(tm[5]) if tm else None))
    vo, vs = by['__versions'][4], by['__versions'][5]
    versions = {}
    for i in range(0, vs, 64):
        crc, = struct.unpack_from('<Q', d, vo + i)
        versions[d[vo + i + 8:vo + i + 64].split(b'\0')[0].decode()] = crc
    # undefined symbols
    st = by['.symtab']
    strtab = secs[st[6]][1]
    undef = set()
    for i in range(st[5] // 24):
        name_off, info_, other, shndx = struct.unpack_from('<IBBH', d, st[4] + 24 * i)
        if shndx == 0 and name_off:
            undef.add(d[strtab[4] + name_off:d.find(b'\0', strtab[4] + name_off)].decode())
    for s in sorted(undef | {'module_layout'}):
        if s not in versions:
            bad.append('no CRC for %s' % s)
        elif symvers.get(s) != versions[s]:
            bad.append('CRC of %s is %x, kernel has %s' % (s, versions[s], symvers.get(s)))
    print('%d imported symbols, each with the kernel\'s CRC' % len(undef) if not any(
        b.startswith(('no CRC', 'CRC')) for b in bad) else 'CRC problems')
    # sections: everything the loader allocates must be of a known kind
    known = re.compile(r'^(\.text|\.init\.text|\.exit\.text|\.rodata.*|\.data|\.bss|__param|\.modinfo|'
                       r'__mcount_loc|\.gnu\.linkonce\.this_module|__versions|\.plt|\.init\.plt|'
                       r'\.text\.ftrace_trampoline|\.note\..*)$')
    for n, s in secs:
        if s[2] & 2 and not known.match(n):  # SHF_ALLOC
            bad.append('unexpected section %s' % n)
        if n.startswith('.debug'):
            bad.append('debug info left in (%s)' % n)
    # relocation types the 4.19 arm64 loader handles (arch/arm64/kernel/module.c)
    ok_rel = {0, 256, 299} | set(range(257, 281)) | set(range(282, 294))
    for n, s in secs:
        if s[1] == 4 and secs[s[7]][1][2] & 2:  # SHT_RELA for an allocated section
            for i in range(s[5] // 24):
                t = struct.unpack_from('<Q', d, s[4] + 24 * i + 8)[0] & 0xffffffff
                if t not in ok_rel:
                    bad.append('relocation type %d in %s' % (t, n))
                    break
    if bad:
        print('\n'.join('FAIL ' + b for b in bad))
        sys.exit(1)
    print('vermagic, struct module size, sections and relocations OK')


if __name__ == '__main__':
    cmds = {'symvers': cmd_symvers, 'code': cmd_code, 'ko': cmd_ko}
    if len(sys.argv) < 3 or sys.argv[1] not in cmds:
        sys.exit(__doc__)
    cmds[sys.argv[1]](*sys.argv[2:])
