/* SPDX-License-Identifier: GPL-2.0 */
/*
 * Stand-ins for hyn_suspend() and hyn_resume() with the same instructions as Rabbit's kernel
 * (see the tables in ../r1_dt2w.c); only addresses differ. The ftrace call is a NOP, as it is at
 * run time. Build with -DBAD_CODE for a copy that r1_dt2w must refuse.
 */
	.text
	.p2align 2
	.globl	hyn_suspend
	.type	hyn_suspend, %function
hyn_suspend:
	stp	x29, x30, [sp, #-32]!
	str	x19, [sp, #16]
	mov	x29, sp
	nop
	adrp	x0, fake_fmt
	adrp	x1, fake_name
	add	x0, x0, :lo12:fake_fmt
	add	x1, x1, :lo12:fake_name
	bl	printk
	bl	hyn_esd_suspend
	adrp	x19, fake_ts_ptr
	ldr	x8, [x19, :lo12:fake_ts_ptr]
	ldrb	w9, [x8, #169]
	cbnz	w9, 1f
	ldr	w0, [x8, #172]
	bl	disable_irq
	ldr	x8, [x19, :lo12:fake_ts_ptr]
	mov	w9, #1
	strb	w9, [x8, #169]
1:	bl	hyn_enter_deep_sleep
	bl	och1970_suspend
	adrp	x0, fake_fmt2
	adrp	x1, fake_name
	add	x0, x0, :lo12:fake_fmt2
	add	x1, x1, :lo12:fake_name
#ifdef BAD_CODE
	mov	w2, #0x6f8
#else
	mov	w2, #0x6f9
#endif
	bl	printk
	ldr	x19, [sp, #16]
	ldp	x29, x30, [sp], #32
	ret
	.size	hyn_suspend, . - hyn_suspend

	.globl	hyn_resume
	.type	hyn_resume, %function
hyn_resume:
	stp	x29, x30, [sp, #-32]!
	stp	x20, x19, [sp, #16]
	mov	x29, sp
	nop
	adrp	x19, fake_fmt
	add	x19, x19, :lo12:fake_fmt
	adrp	x1, fake_name
	add	x1, x1, :lo12:fake_name
	mov	x0, x19
	bl	printk
	mov	w0, #0x28
	bl	hyn_reset_proc
	adrp	x20, fake_name
	add	x20, x20, :lo12:fake_name
	mov	x0, x19
	mov	x1, x20
	bl	printk
	adrp	x19, fake_ts_ptr
	ldr	x8, [x19, :lo12:fake_ts_ptr]
	mov	w1, #1
	mov	w2, #0x14a
	mov	w3, wzr
	ldr	x0, [x8, #24]
	bl	input_event
	ldr	x8, [x19, :lo12:fake_ts_ptr]
	mov	w2, #2
	mov	w1, wzr
	mov	w3, wzr
	ldr	x0, [x8, #24]
	bl	input_event
	ldr	x8, [x19, :lo12:fake_ts_ptr]
	mov	w1, wzr
	mov	w2, wzr
	mov	w3, wzr
	ldr	x0, [x8, #24]
	bl	input_event
	adrp	x0, fake_fmt2
	add	x0, x0, :lo12:fake_fmt2
	mov	w2, #0xe1
	mov	x1, x20
	bl	printk
	ldr	x8, [x19, :lo12:fake_ts_ptr]
	mov	w1, wzr
	ldrb	w9, [x8, #408]
	ldr	x0, [x8, #8]
	strb	wzr, [x8, #182]
	cmp	w9, #1
	cset	w2, eq
	bl	hynitron_touch_setmode
	bl	hyn_esd_resume
	bl	och1970_resume
	ldr	x8, [x19, :lo12:fake_ts_ptr]
	ldrb	w9, [x8, #169]
	cbz	w9, 1f
	ldr	w0, [x8, #172]
	bl	enable_irq
	ldr	x8, [x19, :lo12:fake_ts_ptr]
	strb	wzr, [x8, #169]
1:	ldp	x20, x19, [sp, #16]
	ldp	x29, x30, [sp], #32
	ret
	.size	hyn_resume, . - hyn_resume

	/* ends hyn_resume for kallsyms, which sizes module symbols by the next one */
	.globl	fake_hyn_end
	.type	fake_hyn_end, %function
fake_hyn_end:
	ret
	.size	fake_hyn_end, . - fake_hyn_end

	.section .rodata.str1.1, "aMS", %progbits, 1
fake_fmt:	.asciz	"\0016fake_hyn: %s\n"
fake_fmt2:	.asciz	"\0016fake_hyn: %s %d\n"
fake_name:	.asciz	"suspend/resume"
