/* SPDX-License-Identifier: GPL-2.0 OR MIT */
/*
 * The cipher of an encrypted VM disk: AES-256-XTS with the CPU's AES instructions (arm64).
 *
 * One source, two users: bench/native (the App) and arch/um/drivers of our kernel (patch 0142) have the same two
 * files, byte for byte. bench/uml/tests/ubdcrypt fails if they differ. Change both, and never the format: it is what
 * is on the users' disks.
 *
 * Format, version 1. The disk is cut into units of 4096 bytes. A unit's tweak is its number (byte offset / 4096) as a
 * 128-bit little endian number. The first 32 bytes of the key are for the data, the last 32 for the tweak. Any whole
 * 512-byte sector of a unit can be read or written alone, with the same result as if the whole unit had been.
 *
 * Reading, 512 zero bytes on the disk are 512 zero bytes of data: that is what a hole, a discard or WRITE_ZEROES
 * leaves. Writing, zeroes are encrypted like all other data.
 *
 * One key, one disk. The place in the disk is all that goes into a tweak: of two disks with the same key the files show
 * where their data is the same, and a sector moved from one to the other at the same place decrypts to what it was.
 */
#ifndef VMXTS_H
#define VMXTS_H

#include <stddef.h>
#include <stdint.h>

#define VMX_UNIT	4096
#define VMX_SECTOR	512
#define VMX_KEY		64
#define VMX_CHECK	16

/* The expanded key. As secret as the key itself: vmx_wipe() it, and mind where it is copied to */
struct vmx_key {
	uint8_t enc[15][16], dec[15][16], twk[15][16];
} __attribute__((aligned(16)));

/* Has this CPU the instructions? Nothing below may be called if not: SIGILL */
int vmx_usable(void);

void vmx_setkey(struct vmx_key *k, const uint8_t key[VMX_KEY]);

/*
 * len bytes that are at byte offset off of the disk, both multiples of 512. dst and src are the same or do not
 * overlap, and need no alignment. dec: 0 encrypts, 1 decrypts.
 */
void vmx_crypt(const struct vmx_key *k, void *dst, const void *src, size_t len, uint64_t off, int dec);

/*
 * 16 zero bytes, encrypted as the first ones of unit 2^64 - 1, which no disk has. Who gets a key from somewhere else
 * compares it with the value that came along: that covers the key's way as well as the code on this CPU.
 */
void vmx_check(const struct vmx_key *k, uint8_t out[VMX_CHECK]);

/* memset(p, 0, len) that the compiler does not leave out */
void vmx_wipe(void *p, size_t len);

#endif
