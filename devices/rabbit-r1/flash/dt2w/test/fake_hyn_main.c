// SPDX-License-Identifier: GPL-2.0
/*
 * fake_hyn: a stand-in for the R1's Hynitron touch driver, to test r1_dt2w in QEMU.
 *
 * It owns an IRQ named "Hynitron Touch Int" on the kernel's dummy irq chip, an input device
 * "mtk-tpd" that reports like hyn_ts (multi-touch protocol A), and hyn_suspend()/hyn_resume()
 * written in fake_hyn_asm.S with the same instructions as on the R1.
 *
 * /sys/module/fake_hyn/parameters/
 *   screen  write "off" (calls hyn_suspend) or "on" (calls hyn_resume)
 *   cmd     write a touch script, steps separated by ";":
 *             d X Y          one finger down (or moved) at X,Y
 *             d2 X Y X2 Y2   two fingers
 *             u              all fingers up
 *             w MS           wait
 *             irq            raise the touch IRQ once
 *   state   read the IRQ depth, wake depth, driver flag and call counts
 */
#include <linux/delay.h>
#include <linux/input.h>
#include <linux/interrupt.h>
#include <linux/irq.h>
#include <linux/irqdesc.h>
#include <linux/kernel.h>
#include <linux/module.h>
#include <linux/slab.h>
#include <linux/string.h>

#define OFF_CLIENT	8
#define OFF_INPUT	24
#define OFF_IRQ_OFF	169	/* irq_is_disable */
#define OFF_IRQ		172	/* use_irq */
#define OFF_MODE	182	/* work_mode */
#define OFF_LINE	408	/* chip product line */

static u8 fake_ts[512] __aligned(8);
void *fake_ts_ptr = fake_ts;

void hyn_suspend(struct device *dev);
void hyn_resume(struct device *dev);

static unsigned int irq;
static struct input_dev *tpd;
static unsigned int n_esd_s, n_esd_r, n_sleep, n_och_s, n_och_r, n_reset, n_setmode, n_irq;

void hyn_esd_suspend(void) { n_esd_s++; }
void hyn_esd_resume(void) { n_esd_r++; }
void hyn_enter_deep_sleep(void) { n_sleep++; }
void och1970_suspend(void) { n_och_s++; }
void och1970_resume(void) { n_och_r++; }
int hyn_reset_proc(int ms) { n_reset++; msleep(ms); return 0; }
int hynitron_touch_setmode(void *client, int mode, int mut) { n_setmode++; return 0; }

static irqreturn_t fake_irq(int i, void *data)
{
	n_irq++;
	return IRQ_HANDLED;
}

static void contact(int x, int y, int id)
{
	input_report_key(tpd, BTN_TOUCH, 1);
	input_report_abs(tpd, ABS_MT_POSITION_X, x);
	input_report_abs(tpd, ABS_MT_POSITION_Y, y);
	input_report_abs(tpd, ABS_MT_TOUCH_MAJOR, 4);
	input_report_abs(tpd, ABS_MT_WIDTH_MAJOR, 4);
	input_report_abs(tpd, ABS_MT_TRACKING_ID, id);
	input_mt_sync(tpd);
}

static int run_step(char *step)
{
	int a, b, c, d;

	step = strim(step);
	if (!*step)
		return 0;
	if (sscanf(step, "d2 %d %d %d %d", &a, &b, &c, &d) == 4) {
		contact(a, b, 0);
		contact(c, d, 1);
		input_sync(tpd);
	} else if (sscanf(step, "d %d %d", &a, &b) == 2) {
		contact(a, b, 0);
		input_sync(tpd);
	} else if (!strcmp(step, "u")) {
		input_report_key(tpd, BTN_TOUCH, 0);
		input_mt_sync(tpd);
		input_sync(tpd);
	} else if (sscanf(step, "w %d", &a) == 1) {
		msleep(a);
	} else if (!strcmp(step, "irq")) {
		local_irq_disable();
		generic_handle_irq(irq);
		local_irq_enable();
	} else {
		return -EINVAL;
	}
	return 0;
}

static int cmd_set(const char *val, const struct kernel_param *kp)
{
	char *buf = kstrdup(val, GFP_KERNEL), *p, *step;
	int err = 0;

	if (!buf)
		return -ENOMEM;
	p = buf;
	while (!err && (step = strsep(&p, ";")))
		err = run_step(step);
	kfree(buf);
	return err;
}
static const struct kernel_param_ops cmd_ops = { .set = cmd_set };
module_param_cb(cmd, &cmd_ops, NULL, 0200);

static int screen_set(const char *val, const struct kernel_param *kp)
{
	if (sysfs_streq(val, "off"))
		hyn_suspend(NULL);
	else if (sysfs_streq(val, "on"))
		hyn_resume(NULL);
	else
		return -EINVAL;
	return 0;
}
static const struct kernel_param_ops screen_ops = { .set = screen_set };
module_param_cb(screen, &screen_ops, NULL, 0200);

static int state_get(char *buf, const struct kernel_param *kp)
{
	struct irq_desc *desc = irq_to_desc(irq);

	return sprintf(buf,
		"depth=%u wake_depth=%u flag=%u deep_sleeps=%u och_s=%u och_r=%u esd_s=%u esd_r=%u resets=%u setmode=%u irqs=%u\n",
		desc->depth, desc->wake_depth, fake_ts[OFF_IRQ_OFF], n_sleep, n_och_s, n_och_r,
		n_esd_s, n_esd_r, n_reset, n_setmode, n_irq);
}
static const struct kernel_param_ops state_ops = { .get = state_get };
module_param_cb(state, &state_ops, NULL, 0444);

static int __init fake_init(void)
{
	int err;

	/* from IRQ 1 (0 means "none"), and no owner: request_irq() would pin this module */
	err = __irq_alloc_descs(-1, 1, 1, 0, NULL, NULL);
	if (err < 0)
		return err;
	irq = err;
	irq_set_chip_and_handler(irq, &dummy_irq_chip, handle_simple_irq);
	irq_clear_status_flags(irq, IRQ_NOREQUEST | IRQ_NOAUTOEN);
	err = request_irq(irq, fake_irq, 0, "Hynitron Touch Int", NULL);
	if (err)
		goto fail_desc;

	tpd = input_allocate_device();
	if (!tpd) {
		err = -ENOMEM;
		goto fail_irq;
	}
	tpd->name = "mtk-tpd";
	__set_bit(EV_SYN, tpd->evbit);
	input_set_capability(tpd, EV_KEY, BTN_TOUCH);
	__set_bit(INPUT_PROP_DIRECT, tpd->propbit);
	input_set_abs_params(tpd, ABS_MT_TRACKING_ID, 0, 2, 0, 0);
	input_set_abs_params(tpd, ABS_MT_POSITION_X, 0, 480, 0, 0);
	input_set_abs_params(tpd, ABS_MT_POSITION_Y, 0, 640, 0, 0);
	input_set_abs_params(tpd, ABS_MT_TOUCH_MAJOR, 0, 255, 0, 0);
	input_set_abs_params(tpd, ABS_MT_WIDTH_MAJOR, 0, 200, 0, 0);
	err = input_register_device(tpd);
	if (err) {
		input_free_device(tpd);
		goto fail_irq;
	}

	*(void **)(fake_ts + OFF_CLIENT) = fake_ts;
	*(struct input_dev **)(fake_ts + OFF_INPUT) = tpd;
	*(u32 *)(fake_ts + OFF_IRQ) = irq;
	fake_ts[OFF_LINE] = 1;
	fake_ts[OFF_IRQ_OFF] = 0;
	pr_info("fake_hyn: irq %u\n", irq);
	return 0;

fail_irq:
	free_irq(irq, NULL);
fail_desc:
	irq_free_desc(irq);
	return err;
}

static void __exit fake_exit(void)
{
	input_unregister_device(tpd);
	if (fake_ts[OFF_IRQ_OFF])
		enable_irq(irq);
	free_irq(irq, NULL);
	irq_free_desc(irq);
}

module_init(fake_init);
module_exit(fake_exit);
MODULE_LICENSE("GPL v2");
MODULE_DESCRIPTION("Stand-in for the R1 touch driver, for testing r1_dt2w in QEMU");
