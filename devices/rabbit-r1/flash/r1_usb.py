"""Rabbit R1 over USB from macOS. Never flashes, erases or unlocks. Needs only libusb.
  --status   : list MediaTek USB devices (0e8d:2304 rabbitOS, :2000 preloader, :201c fastboot)
  --check    : wait for the powered-off R1 to be plugged in, read the lock state, reboot it
  --fastboot : the same, but leave it in fastboot mode for the other scripts
libusb: set R1_LIBUSB to its path, or install it where it is found (on macOS: brew install libusb).
"""
import ctypes as C, ctypes.util, glob, os, sys, time, tty

MTK = 0x0E8D
PRELOADER_PIDS = {0x2000}
# The only commands this script can send, plus a final plain "reboot".
READ_ONLY = ["getvar:product", "getvar:unlocked", "getvar:secure", "getvar:warranty",
             "getvar:current-slot", "flashing get_unlock_ability"]
WAIT_S = 30 * 60

u8, u16, P = C.c_uint8, C.c_uint16, C.POINTER
class DevDesc(C.Structure):
    _fields_ = [("bLength", u8), ("bDescriptorType", u8), ("bcdUSB", u16), ("cls", u8), ("sub", u8),
                ("proto", u8), ("mps0", u8), ("vid", u16), ("pid", u16), ("bcdDevice", u16),
                ("iMan", u8), ("iProd", u8), ("iSer", u8), ("nConf", u8)]
class EP(C.Structure):
    _fields_ = [("bLength", u8), ("t", u8), ("addr", u8), ("attr", u8), ("mps", u16), ("interval", u8),
                ("refresh", u8), ("synch", u8), ("extra", C.c_void_p), ("extra_len", C.c_int)]
class Alt(C.Structure):
    _fields_ = [("bLength", u8), ("t", u8), ("num", u8), ("alt", u8), ("nEP", u8), ("cls", u8), ("sub", u8),
                ("proto", u8), ("iIntf", u8), ("ep", P(EP)), ("extra", C.c_void_p), ("extra_len", C.c_int)]
class Intf(C.Structure):
    _fields_ = [("alts", P(Alt)), ("n", C.c_int)]
class Conf(C.Structure):
    _fields_ = [("bLength", u8), ("t", u8), ("total", u16), ("nIntf", u8), ("val", u8), ("iConf", u8),
                ("attr", u8), ("maxp", u8), ("intf", P(Intf)), ("extra", C.c_void_p), ("extra_len", C.c_int)]

def load_libusb():
    """R1_LIBUSB first, then the system's search, then Homebrew's two prefixes (brew install libusb)."""
    names = [os.environ.get("R1_LIBUSB"), ctypes.util.find_library("usb-1.0"),
             "/opt/homebrew/lib/libusb-1.0.dylib", "/usr/local/lib/libusb-1.0.dylib", "libusb-1.0.so.0"]
    for name in names:
        if not name:
            continue
        try:
            return C.CDLL(name)
        except OSError:
            continue
    sys.exit("libusb-1.0 not found. Install it (macOS: brew install libusb) or set R1_LIBUSB to the library's path.")

L = load_libusb()
V = C.c_void_p
L.libusb_get_device_list.argtypes = [V, P(P(V))]; L.libusb_get_device_list.restype = C.c_ssize_t
L.libusb_free_device_list.argtypes = [P(V), C.c_int]
L.libusb_get_device_descriptor.argtypes = [V, P(DevDesc)]
L.libusb_get_active_config_descriptor.argtypes = [V, P(P(Conf))]
L.libusb_free_config_descriptor.argtypes = [P(Conf)]
L.libusb_open.argtypes = [V, P(V)]; L.libusb_close.argtypes = [V]
L.libusb_claim_interface.argtypes = [V, C.c_int]; L.libusb_release_interface.argtypes = [V, C.c_int]
L.libusb_bulk_transfer.argtypes = [V, C.c_ubyte, V, C.c_int, P(C.c_int), C.c_uint]
L.libusb_error_name.argtypes = [C.c_int]; L.libusb_error_name.restype = C.c_char_p
ctx = V()
assert L.libusb_init(C.byref(ctx)) == 0
def err(r): return L.libusb_error_name(r).decode()
def log(*a): print(time.strftime("%H:%M:%S"), *a, flush=True)

def scan(visit):
    """Call visit(dev, desc, alts) per device until it returns non-None."""
    lst = P(V)(); n = L.libusb_get_device_list(ctx, C.byref(lst))
    try:
        for i in range(n):
            d = DevDesc()
            if L.libusb_get_device_descriptor(lst[i], C.byref(d)): continue
            alts, cp = [], P(Conf)()
            if L.libusb_get_active_config_descriptor(lst[i], C.byref(cp)) == 0:
                c = cp.contents
                for k in range(c.nIntf):
                    for a in range(c.intf[k].n):
                        x = c.intf[k].alts[a]
                        alts.append((x.num, x.cls, x.sub, x.proto, [(x.ep[e].addr, x.ep[e].attr & 3) for e in range(x.nEP)]))
                L.libusb_free_config_descriptor(cp)
            r = visit(lst[i], d, alts)
            if r is not None: return r
    finally:
        if n >= 0: L.libusb_free_device_list(lst, 1)

def list_mtk():
    def v(dev, d, alts):
        if d.vid == MTK: log(f"{d.vid:04x}:{d.pid:04x}", [a[:4] for a in alts])
    scan(v)

def preloader_present():
    return scan(lambda dev, d, a: True if d.vid == MTK and d.pid in PRELOADER_PIDS else None)

def open_fastboot():
    def v(dev, d, alts):
        for num, cls, sub, proto, eps in alts:
            if (cls, sub, proto) == (255, 66, 3):
                i = [a for a, t in eps if t == 2 and a & 0x80]; o = [a for a, t in eps if t == 2 and not a & 0x80]
                if not i or not o: continue
                h = V(); r = L.libusb_open(dev, C.byref(h))
                if r: log("open failed", err(r)); return None
                r = L.libusb_claim_interface(h, num)
                if r: log("claim failed", err(r)); L.libusb_close(h); return None
                log(f"fastboot device {d.vid:04x}:{d.pid:04x}")
                return h, num, i[0], o[0]
    return scan(v)

def command(fb, cmd):
    h, _, ein, eout = fb; got = C.c_int(); b = cmd.encode()
    r = L.libusb_bulk_transfer(h, eout, C.create_string_buffer(b, len(b)), len(b), C.byref(got), 3000)
    if r: return "USB-WRITE " + err(r)
    out = []
    while True:
        buf = C.create_string_buffer(512)
        r = L.libusb_bulk_transfer(h, ein, buf, 512, C.byref(got), 5000)
        if r: return " | ".join(out + ["USB-READ " + err(r)])
        s = buf.raw[:got.value].decode("latin1").rstrip("\0"); out.append(s)
        if s[:4] in ("OKAY", "FAIL"): return " | ".join(out)

def request_fastboot(port):
    fd = os.open(port, os.O_RDWR | os.O_NOCTTY | os.O_NONBLOCK); seen = b""
    try:
        tty.setraw(fd); end = time.time() + 4
        while time.time() < end:
            try: os.write(fd, b"FASTBOOT")
            except BlockingIOError: pass
            time.sleep(0.04)
            try: seen += os.read(fd, 256)
            except BlockingIOError: pass
            if b"TOOBTSAF" in seen: return True, seen
    except OSError as e:
        log("port closed:", e)
    finally:
        os.close(fd)
    return False, seen

def main():
    stay = "--fastboot" in sys.argv
    if "--status" in sys.argv: return list_mtk()
    if not stay and "--check" not in sys.argv: sys.exit(__doc__)
    before, end = set(glob.glob("/dev/cu.usbmodem*")), time.time() + WAIT_S
    log("ARMED: waiting for preloader or fastboot")
    while time.time() < end:
        fb = open_fastboot()
        if fb:
            res = {}
            for c in READ_ONLY:
                res[c] = command(fb, c); log(f"{c:32} -> {res[c]}")
            if stay: log("staying in fastboot")
            elif res["getvar:unlocked"].startswith("OKAY"): log("reboot ->", command(fb, "reboot"))
            else: log("no clear answer; leaving device in fastboot")
            L.libusb_release_interface(fb[0], fb[1]); L.libusb_close(fb[0]); return
        new = set(glob.glob("/dev/cu.usbmodem*")) - before
        if new and preloader_present():
            port = sorted(new)[0]; log("preloader on", port)
            try: ok, seen = request_fastboot(port)
            except OSError as e: ok, seen = False, str(e).encode()
            log("fastboot request", "ACCEPTED" if ok else "not acknowledged", seen[-40:])
            time.sleep(0.5)
        time.sleep(0.03)
    log("TIMEOUT: nothing detected"); sys.exit(2)
main()
