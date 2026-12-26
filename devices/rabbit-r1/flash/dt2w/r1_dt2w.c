// SPDX-License-Identifier: GPL-2.0
/*
 * r1_dt2w: double tap to wake for the Rabbit R1.
 *
 * Only for Rabbit's kernel 4.19.191-g6d50255ed13e and its built-in Hynitron touch driver (hyn_ts,
 * input device "mtk-tpd", IRQ "Hynitron Touch Int").
 *
 * When the screen goes off, hyn_suspend() disables the touch IRQ and puts the chip into deep sleep.
 * In that kernel, hyn_irq_disable() is inlined into hyn_suspend(): the IRQ is switched off by a
 * "bl disable_irq" at hyn_suspend+0x3c, followed by "irq_is_disable = 1", and the chip is put to
 * sleep by "bl hyn_enter_deep_sleep" at hyn_suspend+0x4c. This module puts a kprobe on each of the
 * two calls and steps over it, so the chip keeps scanning and its IRQ stays on and becomes a wakeup
 * source. The driver's flag still says "disabled", so at the start of hyn_resume() a third kprobe
 * disables the IRQ once (disable_irq_nosync): hyn_resume() then resets the chip with the IRQ off
 * and enables it again exactly as it always does, and the IRQ depth stays balanced.
 *
 * While the screen is off, an input handler on "mtk-tpd" watches for two short taps, and sends
 * KEY_WAKEUP from its own input device "r1-dt2w" when the second finger lifts.
 *
 * Before anything is armed, the code of hyn_suspend() and hyn_resume() is compared word by word
 * with the code this module was written for; any difference and the module refuses to load.
 * enabled=0 (or rmmod) puts everything back at once: no more skips, IRQ disabled again if it was
 * kept on, no wakeup source. A touch chip kept awake then sleeps properly from the next screen-off.
 */
#define pr_fmt(fmt) "r1_dt2w: " fmt

#include <linux/input.h>
#include <linux/interrupt.h>
#include <linux/irq.h>
#include <linux/irqdesc.h>
#include <linux/kallsyms.h>
#include <linux/kernel.h>
#include <linux/kprobes.h>
#include <linux/ktime.h>
#include <linux/module.h>
#include <linux/mutex.h>
#include <linux/pm_wakeup.h>
#include <linux/slab.h>
#include <linux/spinlock.h>
#include <linux/string.h>
#include <linux/workqueue.h>

#define TOUCH_DEV_NAME	"mtk-tpd"
#define TOUCH_IRQ_NAME	"Hynitron Touch Int"

#define AARCH64_NOP	0xd503201fU
#define IS_BL(w)	(((w) & 0xfc000000U) == 0x94000000U)

/* Word index of the ftrace call site ("bl _mcount", a NOP after boot): any BL or NOP is accepted. */
#define MCOUNT_WORD	3

/*
 * The code this module expects, from the kernel in Rabbit's boot.img (rabbitOS 0.8.293). The
 * branch offsets are PC-relative, so KASLR does not change these words.
 */
static const u32 hyn_suspend_code[] = {
	0xa9be7bfd, 0xf9000bf3, 0x910003fd, 0x97d8706b, 0xd0004640, 0xb0005181,
	0x9110dc00, 0x91089421, 0x97da8bea, 0x94000317, 0xd0008e73, 0xf9436e68,
	0x3942a509, 0x350000c9, 0xb940ad00, 0x97daa24f, 0xf9436e68, 0x52800029,
	0x3902a509, 0x97fffd1f, 0x97ffd324, 0x90004ba0, 0xb0005181, 0x91227400,
	0x91089421, 0x5280df22, 0x97da8bd8, 0xf9400bf3, 0xa8c27bfd, 0xd65f03c0,
};
#define SUSPEND_OFF_DISABLE_IRQ	0x3c	/* bl disable_irq   (w0 = touch IRQ) */
#define SUSPEND_OFF_DEEP_SLEEP	0x4c	/* bl hyn_enter_deep_sleep */

static const u32 hyn_resume_code[] = {
	0xa9be7bfd, 0xa9014ff4, 0x910003fd, 0x97d8704d, 0xd0004653, 0x9110de73,
	0xf0004861, 0x9131c021, 0xaa1303e0, 0x97da8bcb, 0x52800500, 0x97fff902,
	0xf0005294, 0x91079694, 0xaa1303e0, 0xaa1403e1, 0x97da8bc4, 0xd0008e73,
	0xf9436e68, 0x52800021, 0x52802942, 0x2a1f03e3, 0xf9400d00, 0x97ff9a27,
	0xf9436e68, 0x52800042, 0x2a1f03e1, 0x2a1f03e3, 0xf9400d00, 0x97ff9a21,
	0xf9436e68, 0x2a1f03e1, 0x2a1f03e2, 0x2a1f03e3, 0xf9400d00, 0x97ff9a1b,
	0x90004ba0, 0x91227400, 0x52801c22, 0xaa1403e1, 0x97da8bac, 0xf9436e68,
	0x2a1f03e1, 0x39466109, 0xf9400500, 0x3902d91f, 0x7100053f, 0x1a9f17e2,
	0x9400057f, 0x94000320, 0x97ffd2d4, 0xf9436e68, 0x3942a509, 0x340000a9,
	0xb940ad00, 0x97daa243, 0xf9436e68, 0x3902a51f, 0xa9414ff4, 0xa8c27bfd,
	0xd65f03c0,
};

/* ---- settings (/sys/module/r1_dt2w/parameters/) ---- */

static bool enabled = true;
static unsigned int tap_ms = 250;	/* longest touch that counts as a tap */
static unsigned int gap_ms = 350;	/* longest time from first lift to second touch */
static unsigned int move_pct = 8;	/* most a tap may move, in % of screen width */
static unsigned int dist_pct = 20;	/* most the two taps may be apart, in % of screen width */
static bool loose_first = true;		/* a lift without a touch (system was asleep) may be tap 1 */
static bool debug;

module_param(tap_ms, uint, 0644);
MODULE_PARM_DESC(tap_ms, "longest touch that counts as a tap, ms (250)");
module_param(gap_ms, uint, 0644);
MODULE_PARM_DESC(gap_ms, "longest pause between the taps, ms (350)");
module_param(move_pct, uint, 0644);
MODULE_PARM_DESC(move_pct, "most a tap may move, % of screen width (8)");
module_param(dist_pct, uint, 0644);
MODULE_PARM_DESC(dist_pct, "most the two taps may be apart, % of screen width (20)");
module_param(loose_first, bool, 0644);
MODULE_PARM_DESC(loose_first, "count a lift whose touch was missed while the system woke up as tap 1 (1)");
module_param(debug, bool, 0644);
MODULE_PARM_DESC(debug, "log every tap decision (0)");

/* ---- state ---- */

static DEFINE_MUTEX(cfg_lock);		/* enabled changes, init, exit */
static DEFINE_SPINLOCK(irq_lock);	/* enabled (writes), owed, wake_armed, alive, skip_sleep */
static bool ready;			/* probes armed */
static unsigned int touch_irq;
static bool owed;			/* we skipped disable_irq: one disable is owed */
static bool wake_armed;			/* irq_set_irq_wake(touch_irq, 1) is in force */
static bool alive;			/* screen off and touch kept on: look for taps */
static bool skip_sleep;			/* this hyn_suspend() call kept the IRQ: skip deep sleep */

static struct wakeup_source *ws;
static struct input_dev *kdev;
static struct work_struct wake_work;
static bool handler_registered;
static bool tpd_connected;

static struct {
	unsigned int kept, sleeps_skipped, taps, doubles, lost_downs, bad_irq;
} stats;

/* ---- the IRQ side ---- */

/* Undo what a kept screen-off changed. Caller holds irq_lock with interrupts off. */
static notrace void release_locked(void)
{
	WRITE_ONCE(alive, false);
	skip_sleep = false;
	if (owed) {
		disable_irq_nosync(touch_irq);
		owed = false;
	}
	if (wake_armed) {
		irq_set_irq_wake(touch_irq, 0);
		wake_armed = false;
	}
}

static void release_all(void)
{
	unsigned long flags;

	spin_lock_irqsave(&irq_lock, flags);
	release_locked();
	spin_unlock_irqrestore(&irq_lock, flags);
}

/* hyn_suspend+0x3c, "bl disable_irq": step over it and keep the touch IRQ on. */
static notrace int pre_disable_irq(struct kprobe *p, struct pt_regs *regs)
{
	if (regs->regs[0] != touch_irq) {
		stats.bad_irq++;
		return 0;
	}
	spin_lock(&irq_lock);
	if (!enabled) {
		spin_unlock(&irq_lock);
		return 0;
	}
	owed = true;
	if (!wake_armed && irq_set_irq_wake(touch_irq, 1) == 0)
		wake_armed = true;
	skip_sleep = true;
	WRITE_ONCE(alive, true);
	spin_unlock(&irq_lock);
	stats.kept++;
	instruction_pointer_set(regs, instruction_pointer(regs) + 4);
	return 1;
}

/* hyn_suspend+0x4c, "bl hyn_enter_deep_sleep": step over it if the IRQ was kept on. */
static notrace int pre_deep_sleep(struct kprobe *p, struct pt_regs *regs)
{
	bool skip;

	spin_lock(&irq_lock);
	skip = skip_sleep && owed;
	skip_sleep = false;
	spin_unlock(&irq_lock);
	if (!skip)
		return 0;
	stats.sleeps_skipped++;
	instruction_pointer_set(regs, instruction_pointer(regs) + 4);
	return 1;
}

/* hyn_resume+0: pay back the skipped disable, so hyn_resume's own enable_irq() balances. */
static notrace int pre_resume(struct kprobe *p, struct pt_regs *regs)
{
	spin_lock(&irq_lock);
	release_locked();
	spin_unlock(&irq_lock);
	return 0;
}

static struct kprobe kp_disable = {
	.symbol_name = "hyn_suspend", .offset = SUSPEND_OFF_DISABLE_IRQ,
	.pre_handler = pre_disable_irq, .flags = KPROBE_FLAG_DISABLED,
};
static struct kprobe kp_sleep = {
	.symbol_name = "hyn_suspend", .offset = SUSPEND_OFF_DEEP_SLEEP,
	.pre_handler = pre_deep_sleep, .flags = KPROBE_FLAG_DISABLED,
};
static struct kprobe kp_resume = {
	.symbol_name = "hyn_resume", .offset = 0,
	.pre_handler = pre_resume, .flags = KPROBE_FLAG_DISABLED,
};

/* ---- tap recognition (runs in input_event() context, under the device's event lock) ---- */

static struct {
	/* frame being collected (protocol A: SYN_MT_REPORT after each contact) */
	int contacts, fx, fy, px, py;
	bool pkt_pos;
	/* current touch */
	int fingers, x0, y0;
	ktime_t t_down, t_last;
	bool spoiled;
	/* first tap waiting for a second one */
	bool have_tap, tap_nopos;
	int tx, ty;
	ktime_t t_tap_up, t_fired;
	int xmax;
} tr;

static void tr_reset(void)
{
	tr.fingers = 0;
	tr.have_tap = false;
}

static void fire(ktime_t now)
{
	if (ktime_ms_delta(now, tr.t_fired) < 1000)
		return;
	tr.t_fired = now;
	stats.doubles++;
	__pm_wakeup_event(ws, 2000);
	queue_work(system_highpri_wq, &wake_work);
}

static void frame_end(int n, int x, int y, ktime_t now)
{
	int move = tr.xmax * READ_ONCE(move_pct) / 100;
	int dist = tr.xmax * READ_ONCE(dist_pct) / 100;
	ktime_t last = tr.t_last;

	tr.t_last = now;
	if (!READ_ONCE(alive)) {
		tr_reset();
		return;
	}
	/* stay awake long enough for a second tap */
	__pm_wakeup_event(ws, READ_ONCE(tap_ms) + READ_ONCE(gap_ms) + 200);

	if (n > 0) {
		if (tr.fingers == 0) {				/* finger down */
			tr.t_down = now;
			tr.x0 = x;
			tr.y0 = y;
			tr.spoiled = false;
			if (tr.have_tap &&
			    (ktime_ms_delta(now, tr.t_tap_up) > READ_ONCE(gap_ms) ||
			     (!tr.tap_nopos && (abs(x - tr.tx) > dist || abs(y - tr.ty) > dist)))) {
				if (debug)
					pr_info("tap 2 too late or too far\n");
				tr.have_tap = false;
			}
		}
		if (n > 1 || abs(x - tr.x0) > move || abs(y - tr.y0) > move ||
		    ktime_ms_delta(now, tr.t_down) > READ_ONCE(tap_ms))
			tr.spoiled = true;
		tr.fingers = n;
		return;
	}

	if (tr.fingers > 0) {					/* finger up */
		tr.fingers = 0;
		if (tr.spoiled || ktime_ms_delta(now, tr.t_down) > READ_ONCE(tap_ms)) {
			if (debug)
				pr_info("not a tap (%lld ms)\n", ktime_ms_delta(now, tr.t_down));
			tr.have_tap = false;
			return;
		}
		stats.taps++;
		if (tr.have_tap) {
			if (debug)
				pr_info("double tap\n");
			tr.have_tap = false;
			fire(now);
			return;
		}
		tr.have_tap = true;
		tr.tap_nopos = false;
		tr.tx = tr.x0;
		tr.ty = tr.y0;
		tr.t_tap_up = now;
		if (debug)
			pr_info("tap 1 at %d,%d\n", tr.tx, tr.ty);
		return;
	}

	/*
	 * A lift with no touch before it, after a quiet spell: the system was asleep and woke up
	 * too late to see the finger. With loose_first it may count as tap 1 (position unknown).
	 */
	if (READ_ONCE(loose_first) && ktime_ms_delta(now, last) > 1000 &&
	    (!tr.have_tap || ktime_ms_delta(now, tr.t_tap_up) > READ_ONCE(gap_ms))) {
		stats.lost_downs++;
		tr.have_tap = true;
		tr.tap_nopos = true;
		tr.t_tap_up = now;
		if (debug)
			pr_info("tap 1 without a touch\n");
	}
}

static void dt2w_event(struct input_handle *handle, unsigned int type, unsigned int code, int value)
{
	if (type == EV_ABS) {
		if (code == ABS_MT_POSITION_X) {
			tr.px = value;
			tr.pkt_pos = true;
		} else if (code == ABS_MT_POSITION_Y) {
			tr.py = value;
			tr.pkt_pos = true;
		}
	} else if (type == EV_SYN && code == SYN_MT_REPORT) {
		if (tr.pkt_pos) {
			if (tr.contacts++ == 0) {
				tr.fx = tr.px;
				tr.fy = tr.py;
			}
		}
		tr.pkt_pos = false;
	} else if (type == EV_SYN && code == SYN_REPORT) {
		if (tr.pkt_pos && tr.contacts == 0) {	/* a contact without SYN_MT_REPORT */
			tr.contacts = 1;
			tr.fx = tr.px;
			tr.fy = tr.py;
		}
		frame_end(tr.contacts, tr.fx, tr.fy, ktime_get());
		tr.contacts = 0;
		tr.pkt_pos = false;
	}
}

static int dt2w_connect(struct input_handler *handler, struct input_dev *dev,
			const struct input_device_id *id)
{
	struct input_handle *handle;
	int err;

	if (!dev->name || strcmp(dev->name, TOUCH_DEV_NAME))
		return -ENODEV;
	if (tpd_connected)
		return -EBUSY;
	if (test_bit(ABS_MT_SLOT, dev->absbit)) {
		pr_err("%s uses MT slots, which this module does not read\n", TOUCH_DEV_NAME);
		return -ENODEV;
	}
	handle = kzalloc(sizeof(*handle), GFP_KERNEL);
	if (!handle)
		return -ENOMEM;
	handle->dev = dev;
	handle->handler = handler;
	handle->name = "r1_dt2w";
	err = input_register_handle(handle);
	if (err)
		goto err_free;
	err = input_open_device(handle);
	if (err)
		goto err_unregister;
	tr.xmax = input_abs_get_max(dev, ABS_MT_POSITION_X);
	if (tr.xmax <= 0)
		tr.xmax = 480;
	tpd_connected = true;
	return 0;

err_unregister:
	input_unregister_handle(handle);
err_free:
	kfree(handle);
	return err;
}

static void dt2w_disconnect(struct input_handle *handle)
{
	input_close_device(handle);
	input_unregister_handle(handle);
	kfree(handle);
	tpd_connected = false;
}

static const struct input_device_id dt2w_ids[] = {
	{
		.flags = INPUT_DEVICE_ID_MATCH_EVBIT | INPUT_DEVICE_ID_MATCH_ABSBIT,
		.evbit = { BIT_MASK(EV_ABS) },
		.absbit = { [BIT_WORD(ABS_MT_POSITION_X)] = BIT_MASK(ABS_MT_POSITION_X) },
	},
	{ },
};

static struct input_handler dt2w_handler = {
	.event = dt2w_event,
	.connect = dt2w_connect,
	.disconnect = dt2w_disconnect,
	.name = "r1_dt2w",
	.id_table = dt2w_ids,
};

static void wake_work_fn(struct work_struct *work)
{
	input_report_key(kdev, KEY_WAKEUP, 1);
	input_sync(kdev);
	input_report_key(kdev, KEY_WAKEUP, 0);
	input_sync(kdev);
	pr_info("double tap: KEY_WAKEUP sent\n");
}

/* ---- enabled and status parameters ---- */

static int enabled_set(const char *val, const struct kernel_param *kp)
{
	unsigned long flags;
	bool v, was;
	int err = kstrtobool(val, &v);

	if (err)
		return err;
	mutex_lock(&cfg_lock);
	spin_lock_irqsave(&irq_lock, flags);
	was = enabled;
	WRITE_ONCE(enabled, v);
	if (ready && !v)
		release_locked();
	spin_unlock_irqrestore(&irq_lock, flags);
	if (ready && was != v)
		pr_info("%s\n", v ? "enabled" : "disabled");
	mutex_unlock(&cfg_lock);
	return 0;
}

static int enabled_get(char *buf, const struct kernel_param *kp)
{
	return sprintf(buf, "%d\n", READ_ONCE(enabled));
}

static const struct kernel_param_ops enabled_ops = {
	.set = enabled_set,
	.get = enabled_get,
};
module_param_cb(enabled, &enabled_ops, NULL, 0644);
MODULE_PARM_DESC(enabled, "1 = double tap wakes the screen, 0 = touch driver as before (1)");

static int status_get(char *buf, const struct kernel_param *kp)
{
	return sprintf(buf,
		"ready=%d enabled=%d irq=%u alive=%d owed=%d wake=%d kept=%u sleeps_skipped=%u taps=%u doubles=%u lost_downs=%u bad_irq=%u\n",
		ready, READ_ONCE(enabled), touch_irq, READ_ONCE(alive), READ_ONCE(owed),
		READ_ONCE(wake_armed), stats.kept, stats.sleeps_skipped, stats.taps, stats.doubles,
		stats.lost_downs, stats.bad_irq);
}

static const struct kernel_param_ops status_ops = {
	.get = status_get,
};
module_param_cb(status, &status_ops, NULL, 0444);
MODULE_PARM_DESC(status, "state and counters (read only)");

/* ---- checks ---- */

/* Find the touch IRQ by its action name; refuse chips whose IRQ calls could sleep. */
static int find_touch_irq(void)
{
	unsigned int i, found = 0;
	int n = 0;

	for (i = 1; i < nr_irqs; i++) {
		struct irq_desc *desc = irq_to_desc(i);
		struct irqaction *a;
		unsigned long flags;
		bool match = false;

		if (!desc)
			continue;
		raw_spin_lock_irqsave(&desc->lock, flags);
		for (a = desc->action; a; a = a->next)
			if (a->name && !strcmp(a->name, TOUCH_IRQ_NAME))
				match = true;
		if (match && desc->irq_data.chip &&
		    (desc->irq_data.chip->irq_bus_lock || desc->irq_data.chip->irq_bus_sync_unlock)) {
			raw_spin_unlock_irqrestore(&desc->lock, flags);
			pr_err("IRQ %u is on a slow bus, not supported\n", i);
			return -ENODEV;
		}
		raw_spin_unlock_irqrestore(&desc->lock, flags);
		if (match) {
			found = i;
			n++;
		}
	}
	if (n != 1) {
		pr_err("found %d IRQs named \"%s\", need exactly 1\n", n, TOUCH_IRQ_NAME);
		return -ENODEV;
	}
	touch_irq = found;
	return 0;
}

#ifdef DT2W_TEST
/*
 * Test builds (QEMU) run against a stand-in driver module at other addresses: there, address
 * fields (BL, ADRP, ADD and LDR immediates) are not compared, and the symbol carries " [module]".
 */
static bool word_ok(u32 w, u32 want)
{
	u32 mask = 0xffffffffU;

	if (IS_BL(want))
		mask = 0xfc000000U;
	else if ((want & 0x9f000000U) == 0x90000000U)
		mask = 0x9f00001fU;
	else if ((want & 0xffc00000U) == 0x91000000U || (want & 0xffc00000U) == 0xf9400000U)
		mask = 0xffc003ffU;
	return (w & mask) == (want & mask);
}

static bool sym_ok(const char *sym, const char *expect)
{
	size_t n = strlen(expect);

	return !strncmp(sym, expect, n) && (sym[n] == '\0' || sym[n] == ' ');
}
#else
#define word_ok(w, want)	((w) == (want))
#define sym_ok(sym, expect)	(!strcmp(sym, expect))
#endif

/* Compare a function's code and size with what this module was written for. */
static int check_code(const char *name, unsigned long addr, const u32 *want, size_t words)
{
	char sym[KSYM_SYMBOL_LEN], expect[KSYM_NAME_LEN + 32];
	size_t i;

	sprint_symbol(sym, addr);
	snprintf(expect, sizeof(expect), "%s+0x0/0x%zx", name, words * 4);
	if (!sym_ok(sym, expect)) {
		pr_err("%s is \"%s\", expected \"%s\"\n", name, sym, expect);
		return -ENODEV;
	}
	for (i = 0; i < words; i++) {
		u32 w = READ_ONCE(((const u32 *)addr)[i]);

		if (i == MCOUNT_WORD ? (IS_BL(w) || w == AARCH64_NOP) : word_ok(w, want[i]))
			continue;
		pr_err("%s+0x%zx is %08x, expected %08x: different kernel, not loading\n",
		       name, i * 4, w, want[i]);
		return -ENODEV;
	}
	return 0;
}

static int arm_probes(void)
{
	unsigned long base;
	int err;

	/* registered disabled: nothing is patched until the code checks pass */
	err = register_kprobe(&kp_resume);
	if (err)
		goto fail0;
	err = register_kprobe(&kp_sleep);
	if (err)
		goto fail1;
	err = register_kprobe(&kp_disable);
	if (err)
		goto fail2;

	base = (unsigned long)kp_disable.addr - SUSPEND_OFF_DISABLE_IRQ;
	err = -ENODEV;
	if ((unsigned long)kp_sleep.addr != base + SUSPEND_OFF_DEEP_SLEEP)
		goto fail3;
	err = check_code("hyn_suspend", base, hyn_suspend_code, ARRAY_SIZE(hyn_suspend_code));
	if (err)
		goto fail3;
	err = check_code("hyn_resume", (unsigned long)kp_resume.addr, hyn_resume_code,
			 ARRAY_SIZE(hyn_resume_code));
	if (err)
		goto fail3;

	/* resume first, the skip last: a skip is never armed without its pay-back */
	err = enable_kprobe(&kp_resume);
	if (!err)
		err = enable_kprobe(&kp_sleep);
	if (!err)
		err = enable_kprobe(&kp_disable);
	if (err)
		goto fail3;
	return 0;

fail3:
	unregister_kprobe(&kp_disable);
fail2:
	unregister_kprobe(&kp_sleep);
fail1:
	unregister_kprobe(&kp_resume);
fail0:
	if (err != -ENODEV)
		pr_err("kprobe setup failed: %d\n", err);
	return err;
}

static void disarm_probes(void)
{
	/* no new skips; unregister waits for running handlers */
	unregister_kprobe(&kp_disable);
	unregister_kprobe(&kp_sleep);
	release_all();
	unregister_kprobe(&kp_resume);
}

/* ---- module ---- */

static void teardown_input(void)
{
	if (handler_registered)
		input_unregister_handler(&dt2w_handler);
	handler_registered = false;
	cancel_work_sync(&wake_work);
	if (kdev)
		input_unregister_device(kdev);
	kdev = NULL;
	if (ws)
		wakeup_source_unregister(ws);
	ws = NULL;
}

static int __init dt2w_init(void)
{
	int err;

	INIT_WORK(&wake_work, wake_work_fn);
	err = find_touch_irq();
	if (err)
		return err;

	ws = wakeup_source_register(NULL, "r1_dt2w");
	if (!ws)
		return -ENOMEM;

	kdev = input_allocate_device();
	if (!kdev) {
		err = -ENOMEM;
		goto fail;
	}
	kdev->name = "r1-dt2w";
	kdev->phys = "r1-dt2w/input0";
	kdev->id.bustype = BUS_HOST;
	input_set_capability(kdev, EV_KEY, KEY_WAKEUP);
	err = input_register_device(kdev);
	if (err) {
		input_free_device(kdev);
		kdev = NULL;
		goto fail;
	}

	err = input_register_handler(&dt2w_handler);
	if (err)
		goto fail;
	handler_registered = true;
	if (!tpd_connected) {
		pr_err("input device \"%s\" not found\n", TOUCH_DEV_NAME);
		err = -ENODEV;
		goto fail;
	}

	mutex_lock(&cfg_lock);
	err = arm_probes();
	if (!err)
		ready = true;
	mutex_unlock(&cfg_lock);
	if (err)
		goto fail;

	pr_info("ready: touch IRQ %u, screen width %d, %s\n", touch_irq, tr.xmax,
		READ_ONCE(enabled) ? "enabled" : "disabled");
	return 0;

fail:
	teardown_input();
	return err;
}

static void __exit dt2w_exit(void)
{
	mutex_lock(&cfg_lock);
	disarm_probes();
	ready = false;
	mutex_unlock(&cfg_lock);
	teardown_input();
	pr_info("unloaded\n");
}

module_init(dt2w_init);
module_exit(dt2w_exit);

MODULE_LICENSE("GPL v2");
MODULE_DESCRIPTION("Double tap to wake for the Rabbit R1 (Hynitron touch, Rabbit kernel 4.19.191)");
