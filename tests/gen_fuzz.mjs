// Generates a deterministic, randomised .taud that exercises as much of the
// engine as it can reach: every effect column command, both cell formats,
// 32 and 64 lanes, surround models, envelopes of every kind, IT and SF2
// filters, NNA / duplicate checks (the lane check included), Ixmp patches
// (stereo included), layered and FM metainstruments (chip operators
// included), OPL, PSG and formant instruments (sung from a sample or from a
// chip), table kinds the engine does not know, sample modifications,
// interrupts, mastering, instrument mixing chains (IMix, valid and not),
// lyric instruments (ILyr, valid and not), wide-cell notes with sixteenths
// (65536-TET), 8-bit volume envelopes and pitch extensions (IPit, guarded
// and not); with FUZZ_CTL=1 lane controllers and what instruments make of
// them (IMod, IRel), with FUZZ_RELEASE=1 notes let go and then bent, with FUZZ_LOOPS=1 sample loop lists (ILup), with
// FUZZ_PLUMB=1 the plumbing commands (Z $Dxxx), with FUZZ_HARM=1 harmonic
// filters and layers with chains of their own, with FUZZ_NUMBERS=1 notes
// without an instrument number and numbers without a note, with FUZZ_STEPS=1 quick
// portamentos and arpeggios that go down, with FUZZ_FX=1 the project's own
// effect commands (PEfc), with FUZZ_VOLS=1 volume ranges of single volumes, with
// FUZZ_DITTO=1 dittos and glides in either effect slot, with FUZZ_POOL=1 a
// sample pool of 16 or 32 MiB.
//
//   node tests/gen_fuzz.mjs <microtone-taudplay> SEED OUT.taud
//
// The song is not meant to sound like anything. It is meant to make the C
// port and the JavaScript library disagree if they can.
import { writeFileSync } from "node:fs";
import { pathToFileURL } from "node:url";
import { resolve } from "node:path";

const [root, seedArg, out] = process.argv.slice(2);
const { gzipSync } = await import(pathToFileURL(resolve(root, "core/vendor/fflate.esm.js")).href);
const IMX = await import(pathToFileURL(resolve(root, "core/format/imix-section.js")).href);
const LYR = await import(pathToFileURL(resolve(root, "core/format/lyric-section.js")).href);

let seed = (+seedArg >>> 0) || 1;
const rnd = () => { seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0; return seed / 4294967296; };
const ri = (lo, hi) => lo + Math.floor(rnd() * (hi - lo + 1));
const pick = (a) => a[Math.floor(rnd() * a.length)];
const chance = (p) => rnd() < p;
// The overlay knobs' own stream: what they draw never moves the song's.
let ctlSeed = (Math.imul(+seedArg >>> 0, 0x9e3779b1) ^ 0x422) >>> 0;
const crnd = () => { ctlSeed = (Math.imul(ctlSeed, 1664525) + 1013904223) >>> 0; return ctlSeed / 4294967296; };
const cri = (lo, hi) => lo + Math.floor(crnd() * (hi - lo + 1));
const cpick = (a) => a[Math.floor(crnd() * a.length)];
const cchance = (p) => crnd() < p;
// FUZZ_LOOPS, FUZZ_HARM, FUZZ_PLUMB, FUZZ_RELEASE: below, where each is laid on.
const denseLoops = process.env.FUZZ_LOOPS === "1";
const denseHarm = process.env.FUZZ_HARM === "1";
const densePlumb = process.env.FUZZ_PLUMB === "1";
const denseRelease = process.env.FUZZ_RELEASE === "1";

const variant = +seedArg % 4;          // 0: v2 stereo, 1: v2 64-lane, 2: v3 planar, 3: v3 spatial
const wide = variant >= 2;
const lanes64 = variant === 1;
const surround = variant === 2 ? 1 : variant === 3 ? 2 : 0;
const fmtVer = wide ? 3 : 2;
const numLanes = lanes64 ? ri(33, 40) : ri(4, 10);

// FUZZ_REPEAT=1: every note is one of four pitches, each with its own
// sixteenths in a wide-cell song (65536-TET), played on three sample
// instruments whose Duplicate Check is the same-note kind — so the same pitch
// comes round again on a lane still sounding it, and the check's same-note
// test has something to find. $3355 + 9/16 sits just past a semitone's
// rounding edge, where a glissando (S $1x, switched on and off in a wide
// cell's second effect column) snaps up only if the fraction is kept.
const denseRepeat = process.env.FUZZ_REPEAT === "1";
const REPEAT_NOTES = [0x3355, 0x4000, 0x4abc, 0x5123];
const REPEAT_FINE = new Map([[0x3355, 9], [0x4000, 0], [0x4abc, 8], [0x5123, 3]]);

// ── sample pool ──
// FUZZ_POOL=1: a pool of 16 MiB (odd seeds) or 32 (file format §3), the first
// three samples at its start and the others at its far end. Nothing is drawn
// for it.
const densePool = process.env.FUZZ_POOL === "1";
const SAMPLEBIN = !densePool ? 8388608 : (+seedArg & 1) !== 0 ? 16777216 : 33554432, INSTBIN = 262144;
const image = new Uint8Array(SAMPLEBIN + INSTBIN);
const samples = [];
let poolPos = 16;
function addSample(len, fn) {
  if (densePool && samples.length === 3) poolPos = SAMPLEBIN - 3000000;
  const ptr = poolPos;
  for (let i = 0; i < len; i++) image[ptr + i] = Math.max(0, Math.min(255, Math.round(127.5 + 127.5 * fn(i, len))));
  poolPos += len + ri(0, 64);
  samples.push({ ptr, len });
  return samples.length - 1;
}
addSample(64, (i, n) => Math.sin((2 * Math.PI * i) / n));
addSample(128, (i, n) => (2 * i) / n - 1);
addSample(32, (i, n) => (i < n / 2 ? 0.8 : -0.8));
addSample(4000, (i, n) => (rnd() * 2 - 1) * Math.exp(-i / 700));
addSample(12000, (i, n) => Math.sin(i * 0.05 + Math.sin(i * 0.013) * 3) * (1 - i / n));
addSample(256, (i, n) => Math.sin((2 * Math.PI * i) / n) * 0.5 + Math.sin((6 * Math.PI * i) / n) * 0.3);
for (let k = 0; k < 4; k++) {
  const f = 0.01 + rnd() * 0.2;
  addSample(ri(200, 9000), (i) => Math.sin(i * f) * (rnd() < 0.05 ? 0.3 : 1));
}

// ── instruments ──
const rec = (idx) => image.subarray(SAMPLEBIN + idx * 256, SAMPLEBIN + (idx + 1) * 256);
const w16 = (b, o, v) => { b[o] = v & 0xff; b[o + 1] = (v >>> 8) & 0xff; };
const w32 = (b, o, v) => { w16(b, o, v & 0xffff); w16(b, o + 2, (v >>> 16) & 0xffff); };

function envWord({ present = true, loop = false, start = 0, end = 0, carry = false, bit7 = false } = {}) {
  return (present ? 1 << 13 : 0) | (loop ? 1 << 5 : 0) | ((start & 0x1f) << 8) | (end & 0x1f) |
    (carry ? 1 << 6 : 0) | (bit7 ? 1 << 7 : 0);
}
function randEnv(b, o, maxVal) {
  const n = ri(2, 24);
  for (let k = 0; k < 25; k++) {
    b[o + 2 * k] = k < n ? ri(0, maxVal) : ri(0, maxVal);
    b[o + 2 * k + 1] = k < n - 1 ? (chance(0.15) ? 0 : ri(1, 90)) : 0;
  }
  return n;
}
function randLoopWords(n, extra = {}) {
  const s = ri(0, n - 1), e = ri(s, n - 1);
  const loop = envWord({ present: true, loop: chance(0.5), start: s, end: e, ...extra });
  const s2 = ri(0, n - 1), e2 = ri(s2, n - 1);
  const sus = chance(0.5) ? (1 << 5) | (s2 << 8) | e2 : 0;
  return [loop, sus];
}

const sampleInsts = [];
for (let idx = 1; idx <= 24; idx++) {
  const b = rec(idx);
  const s = samples[ri(0, samples.length - 1)];
  w32(b, 0, s.ptr);
  w16(b, 4, s.len);
  w16(b, 6, pick([8363, 16726, 22050, 44100, ri(2000, 60000)]));
  w16(b, 8, chance(0.2) ? ri(0, s.len >> 1) : 0);
  const ls = ri(0, s.len - 2), le = ri(ls + 1, s.len);
  w16(b, 10, ls); w16(b, 12, le);
  b[14] = ri(0, 3) | (chance(0.2) ? 4 : 0) | (chance(0.1) ? 0x20 : 0);
  let n = randEnv(b, 21, 63); { const [l, su] = randLoopWords(n, { carry: chance(0.2) }); w16(b, 15, l); w16(b, 189, su); }
  if (chance(0.5)) { n = randEnv(b, 71, 255); const [l, su] = randLoopWords(n, { bit7: chance(0.5) }); w16(b, 17, l); w16(b, 191, su); }
  else w16(b, 17, chance(0.5) ? 1 << 7 : 0);
  if (chance(0.5)) { n = randEnv(b, 121, 255); const [l, su] = randLoopWords(n, { bit7: chance(0.5) }); w16(b, 19, l); w16(b, 193, su); }
  if (chance(0.3)) { n = randEnv(b, 201, 255); const [l, su] = randLoopWords(n, { bit7: chance(0.5) }); w16(b, 197, l); w16(b, 199, su); }
  b[171] = ri(128, 255);
  b[172] = ri(0, 255);
  const sf = chance(0.3);
  b[173] = ri(0, 3) | (sf ? 0x10 : 0);
  b[174] = chance(0.3) ? ri(0, 40) : 0;
  b[175] = chance(0.4) ? ri(0, 255) : 0;
  b[176] = chance(0.3) ? ri(0, 40) : 0;
  b[177] = ri(0, 255);
  // Byte 14 bit 6, 8-bit volume envelopes (full volume 255, not 63), on a
  // quarter of them: picked by a byte already drawn, the nodes widened from
  // 0…63 to 0…255 in place, so every seed's random stream stays as it was.
  if ((b[177] & 3) === 0) {
    b[14] |= 0x40;
    for (let k = 0; k < 25; k++) b[21 + 2 * k] = (b[21 + 2 * k] << 2) | (b[21 + 2 * k] >> 4);
  }
  w16(b, 178, ri(0x3000, 0x7000));
  b[180] = chance(0.3) ? ri(0, 255) : 0;
  b[181] = chance(0.3) ? ri(0, 60) : 0;
  b[182] = chance(0.5) ? ri(0, 255) : 0xff;
  b[183] = ri(0, 255);
  w16(b, 184, chance(0.3) ? ri(0, 0xffff) : 0);
  b[186] = ri(0, 255);
  b[187] = chance(0.4) ? ri(0, 255) : 0;
  b[188] = chance(0.3) ? ri(0, 255) : 0;
  b[195] = chance(0.3) ? ri(0, 255) : 0;
  if (denseRepeat) b[195] = (b[195] & 0xcc) | 0x01;  // type 1 (same note), the action as drawn
  b[196] = chance(0.5) ? ri(1, 255) : 0;
  b[251] = chance(0.3) ? ri(0, 255) : 0;
  b[252] = ri(0, 255); b[253] = ri(0, 255); b[254] = ri(0, 255);
  sampleInsts.push(idx);
}

// The ordinary fields of a typed record (OPL type 8, formant type 1): bytes
// 4…196 and 251…255, the second pitch/filter slot left to the type's block.
function typedFields(b, s) {
  w16(b, 4, s ? s.len : ri(0, 0xffff));
  w16(b, 6, chance(0.3) ? 0 : pick([8363, 16726, 22050, ri(2000, 40000)]));
  w16(b, 8, 0);
  const len = s ? s.len : 64;
  const ls = ri(0, len - 2), le = ri(ls + 1, len);
  w16(b, 10, ls); w16(b, 12, le);
  b[14] = ri(0, 3) | (chance(0.2) ? 4 : 0);
  if (chance(0.5)) { const n = randEnv(b, 21, 63); const [l, su] = randLoopWords(n, { carry: chance(0.2) }); w16(b, 15, l); w16(b, 189, su); }
  else { for (let k = 0; k < 25; k++) b[21 + 2 * k] = chance(0.5) ? 0x3f : ri(0, 63); w16(b, 15, 0); }
  if (chance(0.3)) { const n = randEnv(b, 71, 255); const [l, su] = randLoopWords(n); w16(b, 17, l); w16(b, 191, su); }
  if (chance(0.3)) { const n = randEnv(b, 121, 255); const [l, su] = randLoopWords(n, { bit7: chance(0.5) }); w16(b, 19, l); w16(b, 193, su); }
  b[171] = ri(128, 255);
  b[172] = ri(0, 255);
  b[173] = ri(0, 3) | (chance(0.3) ? 0x10 : 0);
  b[174] = chance(0.3) ? ri(0, 40) : 0;
  b[175] = chance(0.3) ? ri(0, 255) : 0;
  b[177] = ri(0, 255);
  // Byte 14 bit 6, 8-bit volume envelopes (full volume 255, not 63), on a
  // quarter of them: picked by a byte already drawn, the nodes widened from
  // 0…63 to 0…255 in place, so every seed's random stream stays as it was.
  if ((b[177] & 3) === 0) {
    b[14] |= 0x40;
    for (let k = 0; k < 25; k++) b[21 + 2 * k] = (b[21 + 2 * k] << 2) | (b[21 + 2 * k] >> 4);
  }
  w16(b, 178, 0x5000);
  b[182] = chance(0.4) ? ri(0, 255) : 0xff;
  b[183] = ri(0, 255);
  w16(b, 184, chance(0.3) ? ri(0, 0xffff) : 0);
  b[186] = pick([0, 1, 1, 2, 3]) | (chance(0.2) ? 0x20 : 0) | (ri(0, 7) << 2);
  // FUZZ_RETRIG=1: Q's retrigger follows the NNA (byte 186 bit 6) on half the
  // instruments. Opt-in, so every existing seed keeps its stream.
  if (process.env.FUZZ_RETRIG && chance(0.5)) b[186] |= 0x40;
  b[187] = chance(0.3) ? ri(0, 255) : 0;
  b[188] = chance(0.3) ? ri(0, 255) : 0;
  b[195] = chance(0.5) ? ri(0, 255) : pick([0x04, 0x14, 0x24, 0x10, 0x02, 0x06]);
  b[196] = chance(0.5) ? ri(1, 255) : 0;
  b[251] = chance(0.3) ? ri(0, 255) : 0;
}

// OPL instruments (type 8): every kind, random registers.
const oplInsts = [];
for (let idx = 50; idx < 56; idx++) {
  const b = rec(idx);
  b.fill(0);
  b.set([0x80, 0x00, 0xff, 0xff], 0);
  typedFields(b, null);
  const blk = b.subarray(197, 251);
  blk[0] = (idx === 50 ? 0 : idx === 51 ? 1 : ri(0, 6)) | (ri(0, 15) << 3);
  blk[1] = ri(0, 15); blk[2] = ri(0, 1); blk[3] = ri(0, 15);
  w16(blk, 4, ri(-3000, 3000) & 0xffff);
  for (let k = 0; k < 4; k++) {
    const o = 6 + k * 5;
    blk[o] = ri(0, 255); blk[o + 1] = chance(0.5) ? ri(0, 63) : ri(0, 255);
    blk[o + 2] = (ri(1, 15) << 4) | ri(0, 15); blk[o + 3] = ri(0, 255); blk[o + 4] = ri(0, 7);
  }
  oplInsts.push(idx);
}

// PSG instruments (type 9): two oscillators, every waveform, both mixes,
// mutes, the chip envelope, tremolo/vibrato, X resets and the auto-advance.
const psgInsts = [];
for (let idx = 70; idx < 76; idx++) {
  const b = rec(idx);
  b.fill(0);
  b.set([0x90, 0x00, 0xff, 0xff], 0);
  typedFields(b, null);
  const blk = b.subarray(197, 251);
  blk[0] = (chance(0.5) ? 1 : 0) | (chance(0.15) ? 4 : 0) | (chance(0.15) ? 8 : 0) | (chance(0.1) ? ri(0, 255) & 0xf2 : 0);
  blk[1] = chance(0.2) ? ri(0, 255) : 0;
  for (let k = 0; k < 2; k++) {
    const o = 2 + k * 12;
    const wave = idx === 70 + k ? ri(1, 7) : ri(0, 15);
    blk[o] = (wave << 4) | ri(1, 15);
    blk[o + 1] = (ri(0, 15) << 4) | ri(0, 15);
    blk[o + 2] = (ri(1, 15) << 4) | ri(0, 15);
    blk[o + 3] = (ri(0, 3) << 6) | (chance(0.6) ? ri(0, 20) : ri(0, 63));
    blk[o + 4] = ri(0, 255);
    blk[o + 5] = chance(0.4) ? 0 : pick([1, 2, 4, 8, ri(1, 255)]);
    blk[o + 6] = ri(0, 3) | (chance(0.1) ? ri(0, 255) & 0xfc : 0);
    if (chance(0.1)) for (let j = 7; j < 12; j++) blk[o + j] = ri(0, 255);
  }
  psgInsts.push(idx);
}

// Formant instruments (type 1): a source, a vowel, consonant slots, a glide.
const CONS_IDS = [0, 0, 1, 2, 3, 4, 5, 7, 9, 10, 11, 13, 14, 15, 16, 32, 34, 37, 40, 41, 44, 45, 48, 49, 50, 51,
  52, 54, 55, 56, 58, 60, 62, 64, 66, 67, 68, 69, 70, 72, 74, 80, 81, 83, 85, 86, 88, 90, 96, 98, 100, 104, 105, 200,
  17, 18, 19, 20, 21, 75, 106, 107, 108, 109, 110, 111, 111];
const formantInsts = [];
for (let idx = 60; idx < 68; idx++) {
  const b = rec(idx);
  b.fill(0);
  b.set([0x10, 0x00, 0xff, 0xff], 0);
  // The source instrument (bits 8…9 in byte 0, 0…7 in byte 1): a chip one
  // sings from it; anything else (itself, a sample, a formant) is ignored.
  if (idx >= 64 || chance(0.25)) {
    const src = idx >= 66 ? pick(psgInsts) : idx >= 64 ? pick(oplInsts)
      : pick([...oplInsts, ...psgInsts, idx, 1, 61, 999]);
    b[0] |= (src >>> 8) & 3;
    b[1] = src & 0xff;
  }
  const s = samples[pick([0, 1, 2, 5, ri(0, samples.length - 1)])];
  typedFields(b, s);
  const blk = b.subarray(197, 251);
  blk[0] = s.ptr & 0xff; blk[1] = (s.ptr >>> 8) & 0xff; blk[2] = (s.ptr >>> 16) & 0xff;
  blk[3] = ri(0, 255); blk[4] = ri(0, 255); blk[5] = ri(0, 255);
  blk[6] = pick([0, 64, ri(0, 255)]);
  // The reference note (0 = no vowel: a syllabic consonant) and bit 15, a
  // nasalised vowel.
  w16(blk, 7, pick([0x4000, 0x5000, ri(0x3000, 0x7000), 0, 0]) | (chance(0.3) ? 0x8000 : 0));
  blk[9] = pick([0, 20, ri(0, 255)]);
  blk[10] = pick([128, ri(64, 192), ri(0, 255)]);
  const lo = pick([s.ptr, 16]);
  w16(blk, 11, lo & 0xffff); blk[13] = lo >>> 16;
  w16(blk, 14, (lo + 4096) & 0xffff); blk[16] = (lo + 4096) >>> 16;
  for (let k = 0; k < 3; k++) {
    const o = 17 + k * 12;
    const ns = samples[ri(0, samples.length - 1)];
    blk[o] = pick(CONS_IDS);
    if (chance(0.6)) {
      blk[o + 1] = ns.ptr & 0xff; blk[o + 2] = (ns.ptr >>> 8) & 0xff; blk[o + 3] = ns.ptr >>> 16;
      w16(blk, o + 4, ns.len); w16(blk, o + 6, chance(0.5) ? 0 : ri(0, ns.len));
      w16(blk, o + 8, chance(0.1) ? 0 : ri(2000, 48000));
    }
    blk[o + 10] = chance(0.5) ? 0 : ri(0, 255);
    blk[o + 11] = chance(0.5) ? 0 : ri(0, 255);
  }
  // CCGVRC's G (bits 0–2), the onset's secondary articulation (3–4), the
  // coda's release (5–6) and R (bit 7).
  blk[53] = (chance(0.5) ? ri(0, 7) : 0) | (ri(0, 3) << 3) | (ri(0, 3) << 5) | (chance(0.3) ? 0x80 : 0);
  // Now and then nothing to say at all: no vowel and no consonant.
  if (chance(0.08)) { w16(blk, 7, 0); blk[17] = 0; blk[29] = 0; blk[41] = 0; }
  formantInsts.push(idx);
}

// Layered metainstruments (type 0) and FM racks (type 4).
// (An FM rack's bit 0 is the editor's Easy Mode mark, not strict layering.
// Its bit 2 is random phase, set with bit 0 — derived, not drawn, so every
// seed's stream is unchanged — and the rack starts each note a random
// fraction of a period into its sound.)
function metaRecord(idx, type, layers, program, strict) {
  const b = rec(idx);
  b.fill(0);
  b[0] = ((type & 0xf) << 4) | (strict ? 1 : 0) | (type === 4 && strict ? 4 : 0);
  b[1] = layers.length;
  b[2] = 0xff; b[3] = 0xff;
  let o = 4;
  for (const l of layers) {
    b[o] = l.inst & 0xff;
    b[o + 1] = l.mix;
    w16(b, o + 2, l.detune & 0xffff);
    w16(b, o + 4, l.ps); w16(b, o + 6, l.pe);
    b[o + 8] = (l.vs & 0x3f) | (((l.inst >>> 8) & 3) << 6);
    b[o + 9] = (l.ve & 0x3f) | (l.fixed ? 0x40 : 0);
    o += 10;
  }
  if (program) {
    // The program area ends at byte 253: byte 255 is the record's IMix id.
    for (const w of program) { if (o + 2 > 254) break; w16(b, o, w); o += 2; }
    if (o + 2 <= 254) w16(b, o, 0xffff);
  }
}
for (let idx = 30; idx < 34; idx++) {
  const nL = ri(1, 4);
  const layers = [];
  for (let k = 0; k < nL; k++) {
    const ps = chance(0.7) ? 0 : ri(0, 0x8000);
    layers.push({ inst: chance(0.75) ? pick(sampleInsts) : pick([...oplInsts, ...psgInsts, ...formantInsts]), mix: ri(100, 200), detune: ri(-2000, 2000),
      ps, pe: chance(0.7) ? 0xffff : ri(ps, 0xffff), vs: 0, ve: chance(0.8) ? 63 : ri(0, 63),
      fixed: chance(0.2) });
  }
  if (layers[0].fixed) layers[0].detune = ri(0x3000, 0x7000);
  for (const l of layers) if (l.fixed) l.detune = ri(0x3000, 0x7000);
  metaRecord(idx, 0, layers, null, chance(0.2));
}
for (let idx = 40; idx < 43; idx++) {
  const nOps = ri(2, 4);
  const ops = [];
  for (let k = 0; k < nOps; k++) {
    // Chip operators (OPL, PSG) are read with phase modulation; a formant
    // instrument is a high meta and is refused.
    ops.push({ inst: chance(0.7) ? pick(sampleInsts.slice(0, 6)) : pick([...oplInsts, ...psgInsts, ...formantInsts]), mix: ri(120, 200), detune: ri(-300, 3000),
      ps: 0, pe: 0xffff, vs: 0, ve: 63, fixed: false });
  }
  // FUZZ_FIXED=1: fixed-frequency operators (item 278, the DX7's FIXED mode),
  // operator 0 included. Opt-in, so the seeds without it keep their streams.
  if (process.env.FUZZ_FIXED) {
    for (const o of ops) if (chance(0.35)) { o.fixed = true; o.detune = ri(0x2000, 0x8000); }
  }
  const progs = [
    [nOps - 1, 0x0400 | 0],
    [0x0800 | 0, 0x0400 | 0],
    [1, 0x0400 | 0, 0, 0xff00],
    [1, 0xff03, 0x0400 | 0, 0xff01],
    [nOps - 1, 0xff02, 0x0400 | 0],
    // A DSP-only principal (Easy Mode's layout): S $Apsd counts past it.
    [1, 0x0000, 0xff01],
    [1, 2, 0xff00, 0x0000, 0xff01],
  ];
  metaRecord(idx, 4, ops, pick(progs).map((w) => (w & 0xff00) === 0xff00 ? w : (w & ~0x3ff) | Math.min(w & 0x3ff, nOps - 1)), chance(0.5));
}
// A full rack: sixteen operators and a program that runs to byte 253 with no
// END — the area's last word — or one word short of it.
{
  const ops = [];
  for (let k = 0; k < 16; k++) {
    ops.push({ inst: pick(sampleInsts.slice(0, 6)), mix: ri(60, 120), detune: ri(-300, 3000),
      ps: 0, pe: 0xffff, vs: 0, ve: 63, fixed: false });
  }
  // 16 × 10 bytes of rack leave bytes 164…253: 45 words. Either all 45 (no
  // END: the area's end ends it) or 44 and END in the area's last word.
  const prog = [1];
  for (let k = 0; k < 21; k++) prog.push(2 + (k % 14), 0xff00);
  prog.push(chance(0.5) ? 0xff03 : 15, ...(chance(0.5) ? [0xff00] : []));
  metaRecord(43, 4, ops, prog, chance(0.5));
}
// Tables of kinds the engine has no reading for (types 2, 3, 5, 7, 10…15):
// the Layered shape, sounding nothing.
for (let idx = 34; idx < 36; idx++) {
  metaRecord(idx, pick([2, 3, 5, 7, 10, 11, 12, 13, 14, 15]),
    [{ inst: pick(sampleInsts), mix: 160, detune: 0, ps: 0, pe: 0xffff, vs: 0, ve: 63, fixed: false }], null, false);
}

// ── volume ranges ──
// FUZZ_VOLS=1: volume ranges of single volumes, for everything that has one: the
// patches (byte 23 bit 7), the layers and operators (IPit's volume group) and,
// with FUZZ_CTL=1, the IMod items (byte 5 bit 0). They meet at three volumes of
// the song's, and most notes are at one of those or the one beside it; a fifth
// have none, and are at their instrument's, which is such a volume too. Now and
// then a table's first entry is one the engine drops. Pair it with FUZZ_ZONES,
// FUZZ_CTL, FUZZ_FX or FUZZ_INSTS=layered|fm. From the overlay knobs' stream.
const denseVols = process.env.FUZZ_VOLS === "1";
const spread = (v) => Math.floor((v * 255 + 31) / 63);      // a legacy cell's volume among 0…255
const VOL_CUTS = !denseVols ? [] : wide ? [cri(1, 90), cri(91, 180), cri(181, 254)] : [cri(1, 20), cri(21, 42), cri(43, 62)];
const volRange = () => {
  const c = wide ? cpick(VOL_CUTS) : spread(cpick(VOL_CUTS)), a = cri(0, 255);
  return cpick([[0, 255], [0, c], [0, c - 1], [c, 255], [c + 1, 255], [c, 255], [c, c], [c, c - 1], [a, cri(a, 255)]]);
};
const tableVols = new Map();    // a table's byte for each of its entries, for its IPit entry
if (denseVols) for (const idx of [30, 31, 32, 33, 40, 41, 42, 43]) {
  const b = rec(idx), bytes = [];
  for (let k = 0; k < b[1]; k++) {
    const o = 4 + k * 10, [lo, hi] = idx >= 40 && k === 0 && cchance(0.7) ? [0, 255] : volRange();
    b[o + 8] = (b[o + 8] & 0xc0) | (lo >> 2);
    b[o + 9] = (b[o + 9] & 0xc0) | (hi >> 2);
    bytes.push((lo & 3) | ((3 - (hi & 3)) << 2) | (cchance(0.1) ? cri(0, 15) << 4 : 0));
  }
  if (idx < 40 && b[1] > 1 && cchance(0.3)) { b[4] = 0; b[12] &= 0x3f; }
  tableVols.set(idx, bytes);
}
if (denseVols) for (const idx of sampleInsts) {
  const b = rec(idx), c = cpick(VOL_CUTS);
  if (cchance(0.7)) b[196] = Math.max(1, (wide ? c : spread(c)) + cri(-1, 1));
  // Half check for a duplicate by the sample (type 2), which they look up at the
  // loudest volume, and leave their notes ringing for it to find.
  if (cchance(0.5)) { b[195] = (b[195] & 0xcc) | 0x02; b[186] = (b[186] & ~3) | cpick([0, 2, 3]); }
}

// ── Ixmp patches ──
function patchRecord(p) {
  const bytes = [];
  let ver = 0x01;
  if (p.extra) ver |= 0x80;
  if (p.vol) ver |= 0x02;
  if (p.chan) ver |= 0x20;
  if (p.fb) ver |= 0x40;
  const b8 = (v) => bytes.push(v & 0xff);
  const b16 = (v) => { b8(v); b8(v >>> 8); };
  const b32 = (v) => { b16(v & 0xffff); b16(v >>> 16); };
  b8(ver); b16(p.ps); b16(p.pe); b8(p.vs); b8(p.ve);
  b32(p.ptr); b16(p.len); b16(p.play); b16(p.ls); b16(p.le); b16(p.rate); b16(p.detune & 0xffff);
  b8(p.loop | (p.wholeVols ? 0x80 : 0)); b8(p.pan); b8(p.dnv); b8(p.vs1); b8(p.vs2); b8(p.vd); b8(p.vr); b8(p.vw);
  if (p.extra) { b32(p.sf ? 1 : 0); b32(0); b16(p.fade); b16(p.cut); b16(p.res); b8(p.atten); }
  if (p.vol) { b16(envWord({ loop: true, start: 1, end: 3 })); b16(0); for (let k = 0; k < 25; k++) { b8(ri(0, 63)); b8(k < 5 ? ri(1, 60) : 0); } }
  if (p.chan) { b8((1 << 4) | p.chanMode); b8(0); b8(0); b8(0); b32(p.ptr2); }
  return bytes;
}
// FUZZ_ZONES=1: overlapping patches (file format §9.11) — every map has 2…5
// patches over a few shared ranges, a quarter of them FALLBACK patches (version
// byte bit 6), and the entry a mode 0…3 (first match, round robin, random, and
// the reserved 3, which plays as first match). Off, the stream is unchanged.
const denseZones = process.env.FUZZ_ZONES === "1";
const ixmp = [];
for (const idx of [...sampleInsts.slice(0, 10), oplInsts[0], psgInsts[0], formantInsts[0]]) {
  if (!denseZones && !denseVols && !chance(0.6)) continue;
  const n = denseZones || denseVols ? ri(2, 5) : ri(1, 3);
  const bytes = [];
  const pitch = [];   // each patch's three pitch words, for an IPit guard
  const smp = [];     // …and its sample fields, for an ILup one
  for (let k = 0; k < n; k++) {
    const s = samples[ri(0, samples.length - 1)], s2 = samples[ri(0, samples.length - 1)];
    const len = Math.min(s.len, s2.len);
    const ls = ri(0, len - 2);
    const pr = {
      ps: k === n - 1 ? 0 : ri(0, 0x6000), pe: 0xffff, vs: 0, ve: 63,
      ptr: s.ptr, len, play: 0, ls, le: ri(ls + 1, len), rate: pick([8363, 22050, 44100]),
      detune: ri(-500, 500), loop: ri(0, 3), pan: chance(0.5) ? 0xff : ri(0, 254), dnv: chance(0.5) ? 0 : ri(1, 255),
      vs1: 0, vs2: 0, vd: 0, vr: 0, vw: 0xff,
      extra: chance(0.5), sf: chance(0.5), fade: ri(0, 200), cut: ri(0, 0xffff), res: ri(0, 0x3ff), atten: ri(0, 255),
      vol: chance(0.3), chan: chance(0.4), chanMode: ri(0, 1), ptr2: s2.ptr,
    };
    if ((denseLoops || denseHarm) && cchance(0.7)) pr.chan = true;     // stereo zones for both
    if (denseZones) {
      pr.ps = pick([0, 0, 0x3000, 0x4800]);
      [pr.vs, pr.ve] = pick([[0, 63], [0, 63], [0, 31], [20, 63]]);
      pr.fb = chance(0.25);
    }
    if (denseVols) {
      if (!denseZones) pr.ps = cpick([0, 0, 0x3000, 0x4800]);
      if (cchance(0.85)) { [pr.vs, pr.ve] = volRange(); pr.wholeVols = true; }
    }
    bytes.push(...patchRecord(pr));
    pitch.push([pr.ps, pr.pe, pr.detune & 0xffff]);
    smp.push([pr.ptr, pr.len, pr.play, pr.ls, pr.le, pr.loop]);
  }
  ixmp.push({ inst: idx, count: n, bytes, pitch, smp, mode: denseZones ? ri(0, 3) : 0 });
}

// ── patterns ──
// S $9xxx, formant control: nasal/rhotic set (and the coda called), a glide
// time (0 included), now and then a reserved argument.
const s9Arg = () => pick([0x9000 | ri(0, 3), 0x9000 | ri(0, 3), 0x9010 | ri(0, 3), 0x9010 | ri(0, 3),
  0x9100 | ri(0, 0xff), 0x9100 | ri(0, 20), 0x9100, 0x9000 | ri(0, 0xfff)]);
// FUZZ_S9=1 makes it half of every effect column command, on far more rows.
const denseS9 = process.env.FUZZ_S9 === "1";
// FUZZ_CUTS=1 does the same for S $70…$76 — the past-note actions (S $70 cuts
// the lane's ghosts, which must ramp out) and the New Note Action overrides
// (S $73 on a layered note cuts every layer on the next one). With
// FUZZ_INSTS=layered the notes are the layered metas and plain samples.
const denseCuts = process.env.FUZZ_CUTS === "1";
// FUZZ_GLIDES=1: tone portamentos (G, L) on lanes that keep going silent —
// a quarter of the notes are cuts — so a G/L often lands with nothing
// sounding and triggers as its note's glide (a lyric instrument then says its
// syllable again and keeps its place). Half of those, in a wide-cell song, are
// delayed by an S $Dx in the second effect column. Pair it with
// FUZZ_LYRIC=1 FUZZ_INSTS=formant.
const denseGlides = process.env.FUZZ_GLIDES === "1";
// FUZZ_ZFADE=1: a third of every effect column command is Z $Exxx, the
// note's own fadeout step (never a spatial slide), which reaches the layer
// children and rides an NNA ghost — pair it with key-offs, which it follows.
const denseZFade = process.env.FUZZ_ZFADE === "1";
const zFadeArg = () => 0xe000 | pick([0, ri(1, 40), ri(1, 40), ri(0, 0xfff)]);
// FUZZ_ROWFX=1: most rows carry one of the row commands that act on a
// sounding note — S $Dxny (a delay of 0 included: it triggers at once, and its
// n/y action still comes), S $2x under vibrato (H) and fine slides (E/F $Fxxx,
// heard across the row), G and L glides (which keep their row's S $Dxny
// action) — and a wide-cell song puts a second one in the second column.
const denseRowFx = process.env.FUZZ_ROWFX === "1";
const dxnyArg = () => 0xd000 | (ri(0, 3) << 8) | (ri(0, 5) << 4) | ri(0, 4);
const rowFx = () => {
  const r = rnd();
  if (r < 0.3) return [0x1c, dxnyArg];
  if (r < 0.45) return [0x1c, () => 0x2000 | (ri(0, 15) << 8)];
  if (r < 0.6) return EFFECTS.find((x) => x[0] === 0x11);
  if (r < 0.8) return [chance(0.5) ? 0x0e : 0x0f, () => 0xf000 | ri(1, 0x300)];
  return glideFx();
};
const cutArg = () => pick([0x7000, 0x7000, 0x7000, 0x7100, 0x7200, 0x7300, 0x7300, 0x7300, 0x7400, 0x7500, 0x7600]);
// FUZZ_CTL=1: six rows in ten carry a lane controller command (! @ # $ % ^,
// opcodes $A1 $C0 $A3 $A4 $A5 $DE; $FF and invalid bytes among the values), a
// wide-cell song a second one or its `:` beside it, a quarter of the notes are
// key-offs, and the instruments get IMod entries (below) and release
// instruments. Pair it with FUZZ_INSTS=layered, whose layers the conditions
// gate. Everything is drawn from a random stream of its own and laid over the
// song, so a seed without it is the song it always was.
// FUZZ_RELEASE=1 (it brings FUZZ_CTL's IMod and IRel, not its rows): a third of
// the rows start a phrase — a note, its key-off, then a G or L with a note and no
// instrument on the lane it left quiet, and an E or F — so that a release that
// still rings is bent; and layered instruments take a modulation wheel that
// moves into and out of their layers' triggers.
const denseCtl = process.env.FUZZ_CTL === "1" || denseRelease;
function overlayReleases(p) {
  for (let r = 0; r + 4 < ROWS; r++) {
    if (!cchance(0.3)) continue;
    const put = (k, note, inst, op, arg) => {
      const o = (r + k) * cellBytes;
      w16(p, o, note); p[o + 2] = inst; p[o + 5] = op; w16(p, o + 6, arg);
      if (wide) { p[o + 10] = 0; w16(p, o + 11, 0); }
    };
    const inst = cpick([...sampleInsts, 30, 30, 31, 31]);
    put(0, cri(0x3800, 0x6000), inst, 0, 0);
    if (inst >= 30) put(1, 0, 0, 0xa1, (cpick([0, 64, 127, cri(0, 127)]) << 8) | cpick([0, 64, 127]));
    else put(1, 1, 0, 0, 0);
    put(2, cri(0x3800, 0x6000), 0, cpick([0x10, 0x10, 0x15]), cri(1, 0x3ff));
    put(3, 0, 0, cpick([0x0e, 0x0f, 0xa1]), cchance(0.3) ? 0xf000 | cri(1, 0xff) : cri(1, 0x100));
    r += 3;
  }
  return p;
}
const ctlByte = () => (cchance(0.25) ? 0xff : cchance(0.05) ? cri(0x80, 0xfe) : cpick([0, 63, 64, 127, cri(0, 127), cri(0, 127)]));
const ctlArg = (op) => (op === 0xde ? (cpick([0, 1, 2, cri(0, 9), 0xff]) << 8) : ctlByte() << 8) | ctlByte();
const ctlOp = () => cpick([0xa1, 0xc0, 0xa3, 0xa3, 0xa3, 0xa4, 0xa5, 0xde]);
function overlayControllers(p) {
  for (let r = 0; r < ROWS; r++) {
    const o = r * cellBytes;
    if ((p[o] | p[o + 1]) !== 0 && cchance(0.25)) { w16(p, o, 1); p[o + 2] = 0; }
    if (!cchance(0.6)) continue;
    const op = ctlOp();
    p[o + 5] = op;
    w16(p, o + 6, ctlArg(op));
    if (wide && cchance(0.6)) {
      const op2 = cchance(0.5) ? 0xba : ctlOp();
      p[o + 10] = op2;
      w16(p, o + 11, ctlArg(op2));
    }
  }
  return p;
}
// FUZZ_ENVPOS=1: half the rows carry `/` ($AF), the envelopes put on a node
// each — $FF, and numbers past the last node, among them — a wide-cell song
// with a `:` beside it, or an S $7x that stops or starts an envelope, or a note
// delay. Laid over the song from a random stream of its own, as FUZZ_CTL is.
const denseEnvPos = process.env.FUZZ_ENVPOS === "1";
const nodeByte = () => (cchance(0.25) ? 0xff : cchance(0.1) ? cri(25, 0xfe) : cri(0, 8));
const nodeArg = () => (nodeByte() << 8) | nodeByte();
function overlayEnvPositions(p) {
  for (let r = 0; r < ROWS; r++) {
    const o = r * cellBytes;
    if (!cchance(0.5)) continue;
    const slots = wide && cchance(0.3) ? [o + 10, o + 5] : [o + 5, o + 10];
    p[slots[0]] = 0xaf;
    w16(p, slots[0] + 1, nodeArg());
    if (!wide || cchance(0.2)) continue;
    const beside = cpick([[0xba, nodeArg()], [0xba, nodeArg()], [0x1c, 0x7000 | (cri(7, 14) << 8)], [0x1c, 0xd000 | (cri(0, 5) << 8)], [0xaf, nodeArg()]]);
    p[slots[1]] = beside[0];
    w16(p, slots[1] + 1, beside[1]);
  }
  return p;
}
// FUZZ_PLUMB=1: the plumbing commands — the glide's pause (Z $D000), the row's
// instrument without a strike ($D100, half the time beside a glide), instrument
// numbers that wait for the loop's end and stop doing so ($D111, $D110), the
// envelopes at a tick ($DFxx), a strike that keeps them ($DFFF), one no player
// knows — with the oscillators' eight waveforms (S $3x…$5x, half a cycle on and
// the wide vibrato among them), the envelopes' stops and starts (S $77…$7E), Q, and instrument numbers alone on their row. Of
// the records, six in ten make the fade-out wait for the volume envelope (byte
// 173 bit 5), and three in ten have a filter envelope that stands wide open at
// times, over a cutoff at its top and no resonance. Laid over the song from the stream FUZZ_CTL uses.
const plumbArg = () => cpick([0xd000, 0xd100, 0xd100, 0xd100, 0xd110, 0xd111, 0xd111, 0xd111, 0xdf00, 0xdf00 | cri(1, 40),
  0xdfff, 0xdfff, 0xd000 | cri(0, 0xfff)]);
const waveFx = () => cpick([[0x1c, (cri(3, 5) << 12) | cri(0, 0xfff)], [0x1c, (cri(3, 5) << 12) | cri(0, 0xfff)],
  [0x1c, 0x7000 | (cri(7, 14) << 8)], [0x1c, 0x7000 | (cri(7, 14) << 8)], [0x11, cri(0, 0xffff)], [0x1b, cri(0, 0xffff)], [0x22, cri(0, 0xffff)], [0x1a, cri(0, 255) << 8], [0x1a, cri(1, 15) << 8]]);
function overlayPlumbing(p) {
  for (let r = 0; r < ROWS; r++) {
    const o = r * cellBytes;
    if ((p[o] | p[o + 1]) === 0 && cchance(0.2)) p[o + 2] = cpick(sampleInsts);
    if (!cchance(0.55)) continue;
    const plumb = cchance(0.6);
    const [op, arg] = plumb ? [0x23, plumbArg()] : waveFx();
    if (!wide) { p[o + 5] = op; w16(p, o + 6, arg); continue; }
    p[o + 10] = op;
    w16(p, o + 11, arg);
    if (cchance(0.5)) { p[o + 5] = plumb ? cpick([0x10, 0x10, 0x15, 0x1a]) : 0x23; w16(p, o + 6, plumb ? cri(0, 0x3ff) : plumbArg()); }
  }
  return p;
}
// FUZZ_NUMBERS=1: a third of the rows start a phrase about whose instrument a
// note plays and which of its patches — a note and then one without a number; a
// number alone, or beside a key-off, a cut, a fade or an interrupt, and then a
// note without one; a note slid far off its key and its instrument named again,
// alone, beside a glide or beside its key-off; with FUZZ_PLUMB=1 a glide whose
// instrument waits for the loop's end (Z $D111), named again once it is in.
// Metainstruments are half of the instruments, and FUZZ_RELEASE's release
// instruments FM racks too. And
// every pattern has S $B0 on row 8 and, on row 11, S $Bx, S $Ex or (a wide
// cell) both, so that a loop meets a pattern delay on its row. Pair it with
// FUZZ_ZONES, FUZZ_RELEASE, FUZZ_PLUMB, or FUZZ_LYRIC=1 FUZZ_INSTS=formant.
// Laid over the song from the stream FUZZ_CTL uses.
const denseNumbers = process.env.FUZZ_NUMBERS === "1";
function overlayNumbers(p) {
  const insts = process.env.FUZZ_INSTS ? instChoices : [...oplInsts, ...psgInsts, ...formantInsts];
  const any = () => (cchance(0.5) && !process.env.FUZZ_INSTS ? cri(0, 1) * 10 + cri(30, 33)
    : cchance(0.6) && !process.env.FUZZ_INSTS ? cri(1, 10) : cpick(insts));
  const note = () => cri(0x3000, 0x6800);
  const quiet = (o) => { if (wide) p[o + 8] |= 0x30; else p[o + 3] |= 0xc0; p[o + 3] &= wide ? 0 : 0xc0; };
  const put = (r, n, inst, op = 0, arg = 0) => {
    const o = r * cellBytes;
    w16(p, o, n); p[o + 2] = inst; p[o + 5] = op; w16(p, o + 6, arg);
    if (cchance(0.6)) quiet(o);
  };
  for (let r = 0; r + 5 < ROWS; r++) {
    if (!cchance(0.33)) continue;
    const kind = cri(0, densePlumb ? 5 : 3), a = any();
    if (kind === 0) {
      put(r, note(), a, ...(cchance(0.4) ? [0x1c, 0xf000 | cri(0x40, 0xff)] : []));
      put(r + 1, note(), 0);
      r += 1;
    } else if (kind === 1) {
      put(r, note(), a);
      put(r + 1, 0, any());
      put(r + 2, note(), 0);
      r += 2;
    } else if (kind === 2) {
      put(r, note(), a);
      put(r + 1, cpick([1, 1, 1, 2, 3, 4, cri(0x10, 0x1f)]), any());
      put(r + 2, note(), 0);
      r += 2;
    } else if (kind > 3) {
      const s = cri(1, 10);
      put(r, note(), cri(1, 10), 0x23, 0xd111);
      put(r + 1, note(), s, 0x10, cri(0, 0x300));
      put(r + 2, 0, 0); put(r + 3, 0, 0);
      put(r + 4, 0, s, ...(cchance(0.5) ? [0x23, 0xd110] : []));
      r += 4;
    } else {
      const s = process.env.FUZZ_INSTS ? a : cri(1, 10);
      put(r, note(), s);
      put(r + 1, 0, 0, cri(0x0e, 0x0f), cri(0x200, 0x900));
      if (cchance(0.5)) put(r + 2, 0, cchance(0.7) ? s : cri(1, 10));
      else put(r + 2, note(), cchance(0.7) ? s : cri(1, 10), 0x10, cri(0, 0x300));
      put(r + 3, cchance(0.4) ? 1 : 0, cchance(0.6) ? s : 0);
      r += 3;
    }
  }
  const at = (r, slot, arg) => { const o = r * cellBytes + (slot ? 10 : 5); p[o] = 0x1c; w16(p, o + 1, arg); };
  at(8, 0, 0xb000);
  const loop = 0xb000 | (cri(1, 3) << 8), delay = 0xe000 | (cri(1, 2) << 8), which = cri(0, 2);
  at(11, 0, which === 0 ? loop : delay);
  if (wide && which === 2) at(11, 1, loop);
  return p;
}
// FUZZ_STEPS=1: how a pitch step is spread over its tick (engine spec §8.8). Half
// the rows start a phrase: a note, and one or two portamentos whose speed is a
// share of the way, most of them near the two thirds that make a change of note
// of one, the second at times before the first is there; an arpeggio, short or
// (a wide cell) long, whose offsets go down as often as up, or a glissando, and
// on the row after it a slide, a fine slide, a vibrato or nothing. The song's
// tone mode is any of the three, for a portamento counts in hertz in one. Pair
// it with FUZZ_RELEASE=1, whose releases follow such portamentos. Laid over the
// song from the stream FUZZ_CTL uses.
const denseSteps = process.env.FUZZ_STEPS === "1";
function overlaySteps(p, tone) {
  const hz = (n) => 261.6255653005986 * 2 ** ((n - 0x5000) / 4096);
  const put = (r, n, inst, op = 0, arg = 0, op2 = 0, arg2 = 0) => {
    const o = r * cellBytes;
    w16(p, o, n); p[o + 2] = inst; p[o + 5] = op; w16(p, o + 6, arg);
    if (wide) { p[o + 8] = (p[o + 8] & 0x8f) | 0x30; p[o + 3] = 0; p[o + 10] = op2; w16(p, o + 11, arg2); } else p[o + 3] = 0xc0;
  };
  const share = () => cpick([0.5, 0.6, 0.64, 0.66, 0.6667, 0.67, 0.69, 0.75, 0.9, 1, cri(20, 110) / 100]);
  const speed = (a, b) => Math.min(0xffff, Math.max(1, Math.round((tone === 2 ? Math.abs(hz(b) - hz(a)) : Math.abs(b - a)) * share())));
  const offset = () => (cchance(0.5) ? cri(1, 0x1400) : 0x10000 - cri(1, 0x1400));
  const after = () => cpick([[], [], [0x0e, cri(1, 0x80)], [0x0f, cri(1, 0x80)], [0x0f, 0xf000 | cri(1, 0x200)], [0x0e, 0xf000 | cri(1, 0x200)], [0x11, 0x3000 | cri(1, 0xff)]]);
  for (let r = 0; r + 4 < ROWS; r++) {
    if (!cchance(0.5)) continue;
    const inst = cpick([cri(1, 10), cri(1, 10), cri(30, 33), cri(40, 43)]);
    const a = cri(0x3800, 0x6000), b = a + cpick([-1, 1]) * cri(0x40, 0x1800), c = b + cpick([-1, 1]) * cri(0x40, 0x1800);
    put(r, a, inst);
    if (cchance(0.65)) {
      put(r + 1, b, 0, 0x10, speed(a, b));
      if (cchance(0.7)) { put(r + 2, c, 0, 0x10, speed(b, c)); r++; }
      r += 1;
    } else {
      if (cchance(0.25)) put(r + 1, 0, 0, 0x1c, cpick([0x1100, 0x1000]));
      else if (wide && cchance(0.8)) put(r + 1, 0, 0, 0x13, cchance(0.1) ? 0 : offset(), 0xba, cchance(0.1) ? 0 : offset());
      else put(r + 1, 0, 0, 0x13, cri(0, 0x1010));
      put(r + 2, 0, 0, ...after());
      r += 2;
    }
  }
  return p;
}
// FUZZ_FX=1: effectors, the commands a … z (engine spec §5.12; the section is
// written below). A third of the rows start a phrase: a note beside a letter, a
// quarter of them without a number, and on up to four rows after it what may
// come to a key: the letter again with another argument or another letter, alone
// or beside a note, a key-off, a cut or a fade, a slide, a vibrato, a glide, a
// retrigger, a tremor, a past-note action, S $Cx, the sustain pedal, a plain note,
// or a run of the letters that only move the note, more of them than one holds.
// In a wide cell the letter stands in either slot. Of the letters a … j one or two
// are not in the file, and g … j play nothing of their own.
// Pair it with FUZZ_INSTS, FUZZ_RELEASE, FUZZ_ZONES, FUZZ_LYRIC=1
// FUZZ_INSTS=formant. Laid over the song from the stream FUZZ_CTL uses.
const denseFx = process.env.FUZZ_FX === "1";
const FX_KEYS = [0x4000, 0x4abc, 0x5000];     // half the notes: some chords are for these
function overlayEffectors(p) {
  const any = () => (process.env.FUZZ_INSTS ? cpick(instChoices) : cchance(0.55) ? cri(1, 10) : cpick(instChoices));
  const note = () => (cchance(0.5) ? cpick(FX_KEYS) : cri(0x3000, 0x6400));
  const letter = () => 0xe1 + cri(0, 9), arg = () => cpick([0, 0xffff, cri(0, 0xffff), cri(0, 0xffff)]);
  const put = (r, n, inst, op, a) => {
    const o = r * cellBytes, slot = op >= 0xe1 && wide && cchance(0.4) ? 10 : 5;
    w16(p, o, n); p[o + 2] = inst;
    p[o + slot] = op; w16(p, o + slot + 1, a);
    if (cchance(0.6)) { if (wide) p[o + 8] |= 0x30; else p[o + 3] |= 0xc0; p[o + 3] &= wide ? 0 : 0xc0; }
  };
  for (let r = 0; r + 5 < ROWS; r++) {
    if (!cchance(0.35)) continue;
    const fx = letter();
    put(r, note(), cchance(0.75) ? any() : 0, fx, arg());
    for (let n = cri(0, 4); n > 0; n--) {
      r++;
      switch (cri(0, 14)) {
        case 0: case 1: put(r, 0, 0, fx, arg()); break;
        case 2: put(r, 0, 0, letter(), arg()); break;
        case 3: put(r, note(), cchance(0.5) ? any() : 0, fx, arg()); break;
        case 4: put(r, cpick([1, 1, 2, 3, 4]), 0, 0, 0); break;
        case 5: put(r, 0, 0, cpick([0x0e, 0x0f, 0x0d, 0x17]), cri(1, 0x300)); break;
        case 6: put(r, 0, 0, cpick([0x11, 0x1b, 0x12, 0x22, 0x13]), cri(0, 0x7fff)); break;
        case 7: put(r, note(), 0, 0x10, cri(0, 0x400)); break;
        case 8: put(r, 0, 0, 0x1a, cri(0, 255) << 8 | cri(1, 4) << 8); break;
        case 9: put(r, 0, 0, 0x1c, 0x7000 | cri(0, 6) << 8); break;
        case 10: put(r, note(), any(), 0, 0); break;
        case 11: put(r, 0, 0, 0x1c, 0xc000 | cri(0, 3) << 8); break;
        case 12: put(r, 0, 0, 0xa3, 0xff00 | cpick([127, 127, 64, 0])); break;
        case 13: for (let k = 0; k < 5 && r + 5 < ROWS; k++) put(r++, 0, 0, 0xe7 + (cri(0, 1) + k) % 4, arg()); break;
        default: put(r, 0, cchance(0.3) ? any() : 0, 0, 0);
      }
    }
  }
  return p;
}
// FUZZ_DITTO=1: what either effect slot can hold (a legacy cell has the one). Half
// the rows start a ditto (7 $xxyy), in either slot or both: one to four rows with
// most of their fields written, and as many rows as it repeats them over, which
// leave most fields empty and write some of their own, a command in either slot, a
// `:` beside one, an argument without a command, and a 7 that repeats nothing. Of
// the commands a third are glides (G, L), in the second slot as often as in the
// first, and some are a note delay. Laid over the song from the stream FUZZ_CTL uses.
const denseDitto = process.env.FUZZ_DITTO === "1";
function overlayDittos(p) {
  const command = () => cpick([
    [0x10, cri(0, 0x400)], [0x15, cri(0, 255) << 8], [0x10, cri(0, 0x400)], [0x15, cri(0, 255) << 8],
    [0x0d, cri(0, 255) << 8], [0x0e, cri(1, 0x200)], [0x0f, 0xf000 | cri(1, 0x200)], [0x11, cri(0, 0xffff)],
    [0x13, cri(0, 0xffff)], [0x1c, 0xd000 | (cri(0, 3) << 8) | (cri(0, 3) << 4) | cri(0, 3)], [0x01, cri(3, 8) << 8],
    [0xa1, cri(0, 127) << 8], [0xaf, (cri(0, 8) << 8) | cri(0, 8)], [0x1a, cri(1, 255) << 8],
    [0x00, cri(1, 0xffff)], [0x07, cpick([0, 0x0100, 0x0002, 0xff02, 0x0101])]]);
  const fill = (r, own) => {
    const o = r * cellBytes, slot = (at, [op, arg]) => { p[o + at] = op; w16(p, o + at + 1, arg); };
    w16(p, o, cchance(own * 0.8) ? cri(0x3000, 0x6800) : cchance(0.05) ? cri(1, 4) : 0);
    p[o + 2] = cchance(own * 0.8) ? (process.env.FUZZ_INSTS ? cpick(instChoices) : cpick([...sampleInsts.slice(0, 10), cri(30, 33), cri(40, 42)])) : 0;
    const vol = cchance(own), pan = cchance(own);
    p[o + 3] = vol ? (wide ? cri(0, 255) : cri(0, 63)) : wide ? 0 : 0xc0;
    if (wide) { p[o + 4] = p[o + 9] = pan ? cri(0, 255) : 0; p[o + 8] = (vol ? 0 : 0x30) | (pan ? 0 : 3); p[o + 13] = cri(0, 15) << 4; }
    else p[o + 4] = pan ? cri(0, 63) : 0xc0;
    slot(5, cchance(own) ? command() : [0, 0]);
    if (!wide) return;
    slot(10, cchance(own) ? command() : [0, 0]);
    if (!cchance(own * 0.6)) return;
    const first = cchance(0.5);     // a `:` and what it belongs to
    slot(first ? 5 : 10, [0xba, cri(0, 0xffff)]);
    slot(first ? 10 : 5, cpick([[0x13, cri(0, 0xffff)], [0xaf, (cri(0, 8) << 8) | cri(0, 8)], command()]));
  };
  for (let r = 0; r + 17 < ROWS; r++) {
    if (!cchance(0.5)) continue;
    const length = cri(1, 4), times = cri(1, 3), at = r + length;
    for (let k = 0; k < length; k++) fill(r + k, 0.75);
    for (let k = 0; k < length * times; k++) fill(at + k, 0.25);
    const arm = (slot) => { p[at * cellBytes + slot] = 0x07; w16(p, at * cellBytes + slot + 1, (length << 8) | times); };
    const which = wide ? cri(0, 4) : 0;
    if (which < 2 || which === 4) arm(5);
    if (which >= 2) arm(10);
    if (which === 4) p[at * cellBytes + 11] = 1;     // both: the first slot's counts
    r = at + length * times - 1 - (cchance(0.3) ? 1 : 0);
  }
  return p;
}
// …and FUZZ_VOLS=1's volumes (above), on the instruments that have ranges. One
// row in six starts a phrase: a note, its volume moved over another edge, its
// instrument named again alone, and the note struck once more.
function overlayVolumes(p) {
  const volume = (o, v) => { if (wide) { p[o + 3] = v ?? 0; p[o + 8] = (p[o + 8] & ~0x30) | (v === null ? 0x30 : 0); } else p[o + 3] = v ?? 0xc0; };
  const near = () => Math.max(0, cpick(VOL_CUTS) + cri(-1, 1));
  for (let r = 0; r < ROWS; r++) {
    if (r + 3 < ROWS && cchance(0.16)) {
      const inst = process.env.FUZZ_INSTS ? cpick(instChoices) : cri(1, 10), note = cri(0x3000, 0x6800);
      [[note, inst, near()], [0, 0, near()], [0, inst, null], [note, inst, cchance(0.5) ? near() : null]].forEach(([n, i, v], k) => {
        const o = (r + k) * cellBytes;
        w16(p, o, n); p[o + 2] = i; volume(o, v);
        if (k > 0 && p[o + 5] !== 0 && cchance(0.7)) { p[o + 5] = 0; w16(p, o + 6, 0); }
      });
      r += 3;
      continue;
    }
    const o = r * cellBytes, struck = (p[o] | p[o + 1] | p[o + 2]) !== 0;
    if (p[o + 2] !== 0 && !process.env.FUZZ_INSTS && cchance(0.7)) p[o + 2] = cpick([cri(1, 10), cri(1, 10), cri(30, 33), cri(40, 43)]);
    if (!cchance(struck ? 0.85 : 0.1)) continue;
    volume(o, cchance(0.2) ? null : near());
  }
  return p;
}
// FUZZ_LOOPS=1: a tenth more of the rows are key-offs, and the sample
// instruments and their patches — most of them stereo — get loop lists (ILup,
// below).
const EFFECTS = [
  [0x01, () => (pick([0, 1, 2, 4, 8, 12, 16, 20, 5, 9]) << 8)],
  [0x02, () => ri(0, 0xffff)], [0x03, () => ri(0, 0xffff)],
  [0x05, () => chance(0.2) ? 0xffff : ri(0, 0xffff)], [0x06, () => chance(0.2) ? 0xffff : ri(0, 0xffff)],
  [0x07, () => (ri(1, 4) << 8) | ri(1, 4)],
  [0x08, () => ri(0, 0xffff)], [0x09, () => (ri(0, 3) << 12) | ri(0, 255)],
  [0x0a, () => ri(1, 12) << 8],
  [0x0b, () => ri(0, 1)], [0x0c, () => ri(0, 63)],
  [0x0d, () => ri(0, 255) << 8], [0x0e, () => chance(0.3) ? 0xf000 | ri(0, 0xfff) : ri(0, 0x200)],
  [0x0f, () => chance(0.3) ? 0xf000 | ri(0, 0xfff) : ri(0, 0x200)],
  [0x10, () => ri(0, 0x400)], [0x11, () => ri(0, 0xffff)], [0x12, () => ri(0, 0x0f0f)],
  [0x13, () => ri(0, 0xffff)], [0x14, () => ri(0, 255) << 8], [0x15, () => ri(0, 255) << 8],
  [0x16, () => ri(0, 70) << 8], [0x17, () => ri(0, 255) << 8],
  [0x18, () => ri(0, 0x2000)], [0x19, () => ri(0, 255) << 8],
  [0x1a, () => ri(0, 255) << 8], [0x1b, () => ri(0, 0xffff)],
  [0x1c, () => {
    const sub = pick([0, 1, 2, 3, 4, 5, 6, 7, 7, 8, 9, 9, 9, 0xa, 0xa, 0xa, 0xb, 0xc, 0xd, 0xe, 0xf]);
    // S $9 on a formant voice: nasal/rhotic set (and the coda called), a glide
    // time (0 included), now and then a reserved argument.
    if (sub === 9) return s9Arg();
    // S $A on a PSG voice: an auto-advance, a level, the mutes.
    if (sub === 0xa && chance(0.5)) {
      return pick([0xa000 | ri(0, 0xff), 0xa100 | ri(0, 0x3f), 0xa800 | ri(0, 0xff), 0xa900 | ri(0, 0x3f),
        0xaf00 | ri(0, 3), 0xaf00 | ri(0, 0xff), 0xa200 | ri(0, 0xff)]);
    }
    if (sub === 0xd) return 0xd000 | (ri(0, 5) << 8) | (ri(0, 4) << 4) | ri(0, 4);
    if (sub === 0xb) return 0xb000 | (ri(0, 2) << 8);
    if (sub === 0xe) return 0xe000 | (ri(0, 2) << 8);
    return (sub << 12) | ri(0, 0xfff);
  }],
  [0x1d, () => pick([ri(0x20, 0xff) << 8, 0xff00 | ri(0, 255), ri(0, 0x1f), (ri(0xfb, 0xfe) << 8) | ri(0, 255)])],
  [0x1e, () => ri(0, 0xffff)], [0x1f, () => ri(0, 255) << 8],
  [0x20, () => ri(0, 255) << 8], [0x21, () => ri(0, 0xffff)], [0x22, () => ri(0, 0xffff)],
  [0x23, () => chance(0.5) ? 0xf000 | ri(0, 0xfff) : ri(0, 0xfff)],
  [0x04, () => ri(0, 0xffff)],
];
/** G (seven times in ten) or L, with the argument EFFECTS draws for it. */
const glideFx = () => { const op = chance(0.7) ? 0x10 : 0x15; return EFFECTS.find((x) => x[0] === op); };
const ROWS = 64;
const cellBytes = wide ? 16 : 8;
function randNote() {
  const r = rnd();
  if (r < 0.04) return 1;
  if (r < 0.06) return 2;
  if (r < 0.07) return 3;
  if (r < 0.08) return 4;
  if (r < 0.10) return ri(0x10, 0x1f);
  return denseRepeat ? pick(REPEAT_NOTES) : ri(0x3000, 0x7000);
}
// FUZZ_WILD=1 overwrites every OPL, PSG and formant block with random bytes
// (for the sanitizer build: pointers, lengths and rates anywhere at all).
if (process.env.FUZZ_WILD) {
  for (const idx of [...oplInsts, ...psgInsts, ...formantInsts]) {
    const blk = rec(idx).subarray(197, 251);
    for (let k = 0; k < blk.length; k++) blk[k] = ri(0, 255);
    if (formantInsts.includes(idx)) for (let k = 4; k < 15; k++) rec(idx)[k] = ri(0, 255);
  }
}

// FUZZ_INSTS=opl|psg|formant|fm narrows the patterns to one kind, to isolate
// a failure.
const instChoices = process.env.FUZZ_INSTS === "opl" ? oplInsts
  : process.env.FUZZ_INSTS === "psg" ? psgInsts
  : process.env.FUZZ_INSTS === "formant" ? formantInsts
  : process.env.FUZZ_INSTS === "fm" ? [40, 41, 42, 43]
  : process.env.FUZZ_INSTS === "layered" ? [30, 31, 32, 33, 30, 31, 32, 33, ...sampleInsts]
  : denseRepeat ? sampleInsts.slice(0, 3)
  : [...sampleInsts, 30, 31, 32, 33, 34, 35, 40, 41, 42, 43, ...oplInsts, ...oplInsts, ...psgInsts, ...psgInsts,
    ...formantInsts, ...formantInsts];

// ── instrument mixing chains (IMix) ──
// FUZZ_IMIX=0 leaves them out. Blocks are encoded by the JS library's own
// codec, then now and then corrupted, so both readers' strictness is tested
// too: a contradiction drops the block, an out-of-range value is clamped.
const imixSection = [];
if (process.env.FUZZ_IMIX !== "0" && chance(process.env.FUZZ_IMIX ? 1 : 0.7)) {
  const f = (lo, hi) => lo + (hi - lo) * rnd();
  const lfo = () => {
    const sync = chance(0.4);
    return { wave: ri(0, 5), retrigger: chance(0.5), sync, rate: sync ? ri(1 << 16, 64 << 16) : ri(655, 12 << 16), depth: rnd() };
  };
  const eqBand = () => {
    const shape = ri(0, 5);
    return { on: chance(0.85), shape, slope: shape === 0 || shape === 4 ? ri(0, 3) : 0,
      freq: f(25, 18000), gainDb: f(-18, 18), q: f(0.2, 8) };
  };
  const compBand = () => ({ on: chance(0.85), threshDb: f(-45, -3), ratio: f(1, 12), attackMs: f(0.2, 80),
    releaseMs: f(10, 600), kneeDb: f(0, 12), makeupDb: f(-3, 9) });
  const deqBand = () => {
    const freq = f(40, 12000), q = f(0.3, 6), unlinked = chance(0.4);
    return { on: chance(0.6), unlinked, boost: chance(0.3), freq, q, gainDb: f(-9, 9),
      senseFreq: unlinked ? f(40, 12000) : freq, senseQ: unlinked ? f(0.3, 6) : q,
      threshDb: f(-50, -5), ratio: f(1.2, 10), attackMs: f(0.5, 50), releaseMs: f(10, 400),
      rangeDb: f(0, 18), actorDb: f(-12, 12) };
  };
  const gen = {
    itrm: () => ({ gainDb: f(-12, 12) }),
    equ1: () => ({ bands: Array.from({ length: ri(0, 8) }, eqBand) }),
    deq1: () => ({ bands: Array.from({ length: 6 }, deqBand) }),
    comp: () => {
      const n = ri(1, 6);
      const xs = [];
      let x = 60;
      for (let i = 1; i < n; i++) { x *= f(1.6, 4); xs.push(x); }
      return { detector: ri(0, 1), crossovers: xs, bands: Array.from({ length: n }, compBand) };
    },
    satu: () => ({ curve: ri(0, 4), driveDb: f(0, 24), inDb: f(-6, 6), outDb: f(-12, 3), bias: chance(0.5) ? 0 : f(-0.6, 0.6) }),
    unis: () => ({ voices: ri(2, 8), detune: f(0, 60), width: rnd(), spacing: chance(0.5) ? 0 : rnd(),
      detuneLfo: lfo(), widthLfo: lfo() }),
    verb: () => ({ size: rnd(), decay: f(0.2, 6), damping: f(1500, 18000), preDelay: ri(0, 20000) }),
    dlay: () => {
      const sync = chance(0.5);
      const pingPong = chance(0.5), time = sync ? ri(1 << 14, 96 << 16) : ri(66, 1 << 16);
      // Right first (item 301) from the time's parity: no draw of its own, so
      // every seed's random stream is what it was before.
      return { sync, pingPong, pingRight: (time & 1) === 1, time,
        feedback: f(0, 1.1), highCut: f(800, 18000), lowCut: f(30, 900), wow: chance(0.3) ? 0 : rnd(), driveDb: f(0, 18) };
    },
    limi: () => ({ truePeak: chance(0.5), ceilingDb: f(-18, 0), releaseMs: f(5, 400), gainDb: f(-6, 12) }),
    // The expander: no floor (−∞), a floor at the threshold (a pure gate), or one under it.
    expd: () => {
      const threshDb = f(-70, -5);
      const floorDb = chance(0.4) ? -Infinity : chance(0.35) ? threshDb : f(Math.max(-80, threshDb - 30), threshDb);
      return { threshDb, floorDb, ratio: f(1, 8), rangeDb: f(0, 70), attackMs: f(0.1, 40), holdMs: chance(0.3) ? 0 : f(0, 200),
        releaseMs: f(5, 600), hysteresisDb: f(0, 10), detector: ri(0, 1), keyFilter: chance(0.4),
        keyLowCut: f(20, 800), keyHighCut: f(800, 18000) };
    },
    tsh1: () => {
      const n = ri(1, 6);
      const xs = [];
      let x = 60;
      for (let i = 1; i < n; i++) { x *= f(1.6, 4); xs.push(x); }
      return { crossovers: xs, bands: Array.from({ length: n }, () => ({ on: chance(0.85), attackDb: f(-18, 18),
        sustainDb: f(-18, 18), attackMs: f(1, 120), releaseMs: f(10, 1500), outDb: f(-6, 6) })) };
    },
    mxtl: () => ({ swap: chance(0.3), invL: chance(0.3), invR: chance(0.3), removeDc: chance(0.5),
      gainDb: f(-9, 9), width: chance(0.4) ? 1 : f(0, 2) }),
  };
  gen.equ2 = gen.equ1;
  gen.deq2 = gen.deq1;
  // FUZZ_IMIX_KINDS=tsh1,expd draws the equipment from those alone.
  const KINDS = process.env.FUZZ_IMIX_KINDS ? process.env.FUZZ_IMIX_KINDS.split(",") : Object.keys(gen);
  const ids = [];
  const nBlocks = ri(1, 4);
  for (let k = 0; k < nBlocks; k++) {
    const id = chance(0.1) && ids.length ? pick(ids) : ri(1, 12);   // now and then an id twice
    ids.push(id);
    const equipment = {};
    const nEq = chance(0.15) ? 0 : ri(1, 5);
    for (let q = 0; q < nEq; q++) {
      const kind = pick(KINDS);
      equipment[kind] = { bypass: chance(0.1), folded: chance(0.2), dry: chance(0.5) ? 0 : ri(0, 255), ...gen[kind]() };
    }
    const unknown = chance(0.15) ? [{ fourcc: pick(["zzzz", "Xtra"]), bytes: Uint8Array.from({ length: ri(4, 20) }, () => ri(0, 255)) }] : [];
    let bytes = IMX.buildImixBlock({ id, enabled: chance(0.9), bus: chance(0.35), order: ri(0, 1), equipment, unknown });
    if (chance(0.06) && bytes.length > 12) {
      // A known piece declared at a version this reader does not know.
      bytes = Uint8Array.from(bytes);
      bytes[4 + 4 * bytes[3] + 8] |= ri(1, 15);
    }
    if (chance(0.12)) {
      bytes = Uint8Array.from(bytes);
      const n = ri(1, 3);
      for (let i = 0; i < n; i++) {
        const at = ri(0, bytes.length - 1);
        bytes[at] = chance(0.5) ? ri(0, 255) : bytes[at] ^ (1 << ri(0, 7));
      }
    }
    imixSection.push(...bytes);
  }
  if (chance(0.05)) imixSection.push(...Array.from({ length: ri(1, 6) }, () => ri(0, 255)));  // trailing junk
  // Byte 255 of the records: the block, one no block has, or none.
  const targets = [...sampleInsts, 30, 31, 32, 33, 34, 35, 40, 41, 42, 43, ...oplInsts, ...psgInsts, ...formantInsts];
  for (const idx of targets) {
    if (chance(0.45)) rec(idx)[255] = chance(0.9) ? pick(ids) : ri(13, 255);
  }
}
function makePattern() {
  const p = new Uint8Array(ROWS * cellBytes);
  let lastInst = 0;
  for (let r = 0; r < ROWS; r++) {
    const o = r * cellBytes;
    const busy = chance(0.35);
    const note = busy ? (denseGlides && chance(0.25) ? 2 : randNote()) : (chance(0.1) ? 0 : 0);
    let inst = busy && chance(0.8) ? pick(instChoices) : (chance(0.05) ? pick(instChoices) : 0);
    // FUZZ_ZONES=1: a third of the quiet rows name the lane's last instrument
    // again, alone — the byte that re-binds a sounding note (row.c
    // rebind_patch), which must keep the zone it sounds rather than the next turn's.
    if (denseZones) {
      if (busy && inst) lastInst = inst;
      else if (!busy && lastInst && chance(0.3)) inst = lastInst;
    }
    w16(p, o, note);
    p[o + 2] = inst;
    const volEff = chance(0.6) ? 0 : ri(1, 3);
    const hasFx = chance(denseS9 || denseCuts || denseGlides || denseZFade || denseRowFx ? 0.8 : 0.45);
    const [op, argf] = !hasFx ? [0, () => 0] : denseS9 && chance(0.5) ? [0x1c, s9Arg]
      : denseRowFx && chance(0.7) ? rowFx()
      : denseZFade && chance(0.35) ? [0x23, zFadeArg]
      : denseCuts && chance(0.5) ? [0x1c, cutArg]
      : denseGlides && chance(0.6) ? glideFx() : pick(EFFECTS);
    const arg = hasFx ? argf() : 0;
    if (!wide) {
      p[o + 3] = (chance(0.5) ? ri(0, 63) : 0) | ((chance(0.5) ? 3 : volEff) << 6);
      p[o + 4] = (chance(0.4) ? ri(0, 63) : 0) | ((chance(0.6) ? 3 : ri(0, 2)) << 6);
      p[o + 5] = op;
      w16(p, o + 6, arg);
    } else {
      p[o + 3] = chance(0.5) ? ri(0, 255) : 0;
      const az = ri(0, 511);
      p[o + 4] = az & 0xff;
      p[o + 5] = op;
      w16(p, o + 6, arg);
      const panEff = chance(0.6) ? 3 : ri(0, 2);
      p[o + 8] = ((az >>> 8) << 7) | ((chance(0.5) ? 3 : volEff) << 4) | panEff;
      p[o + 9] = ri(0, 255);
      // Byte 13: the note's sixteenths (high nibble — a wide cell's pitch is
      // 65536-TET) on half the cells, sentinels and empty notes included, and
      // junk in the RESERVED low nibble. Read off bytes already drawn, so the
      // random stream stays as it was.
      const fine = denseRepeat && REPEAT_FINE.has(note) ? REPEAT_FINE.get(note)
        : (p[o + 9] & 0x10) !== 0 ? p[o + 9] & 0x0f : 0;
      p[o + 13] = (fine << 4) | (p[o + 4] & 0x0f);
      if (denseRowFx && chance(0.5)) {
        const [op2, a2] = rowFx(); p[o + 10] = op2; w16(p, o + 11, a2());
      } else if (denseGlides && (op === 0x10 || op === 0x15) && chance(0.5)) {
        p[o + 10] = 0x1c; w16(p, o + 11, 0xd000 | (ri(1, 3) << 8));
      } else if (denseRepeat && (p[o + 9] & 0xc0) === 0xc0) {
        // Glissando on (S $11) on one row in eight and off (S $10) on another
        // one in eight: it snaps the four pitches to their semitones.
        p[o + 10] = 0x1c; w16(p, o + 11, (p[o + 9] & 0x20) !== 0 ? 0x1100 : 0x1000 | (p[o + 9] & 0xff));
      } else if (chance(0.3)) {
        if (chance(0.4)) { p[o + 10] = 0xba; w16(p, o + 11, ri(0, 0xffff)); }
        else { const [op2, a2] = pick(EFFECTS); p[o + 10] = op2; w16(p, o + 11, a2()); }
      }
    }
  }
  return p;
}

const songs = [];
const nSongs = ri(1, 2);
for (let s = 0; s < nSongs; s++) {
  const nPats = ri(3, 8);
  const pats = [];
  const tone = denseSteps ? cpick([0, 1, 2, 2]) : 0;
  for (let k = 0; k < nPats; k++) {
    let p = denseCtl && !denseRelease ? overlayControllers(makePattern()) : makePattern();
    if (denseRelease) p = overlayReleases(p);
    if (denseLoops || denseHarm) for (let r = 0; r < ROWS; r++) if (p[r * cellBytes + 2] !== 0 && cchance(0.4)) p[r * cellBytes + 2] = cri(1, 10);
    if (densePlumb) p = overlayPlumbing(p);
    if (denseLoops) for (let r = 0; r < ROWS; r++) if (cchance(0.12)) { w16(p, r * cellBytes, 1); p[r * cellBytes + 2] = 0; }
    if (denseNumbers) p = overlayNumbers(p);
    if (denseSteps) p = overlaySteps(p, tone);
    if (denseDitto) p = overlayDittos(p);
    if (denseFx) p = overlayEffectors(p);
    if (denseVols) p = overlayVolumes(p);
    pats.push(denseEnvPos ? overlayEnvPositions(p) : p);
  }
  const nCues = ri(3, 6);
  const chans = lanes64 ? 64 : 32;
  const stride = chans * 2;
  const cues = new Uint8Array(nCues * stride);
  for (let c = 0; c < nCues; c++) {
    const words = new Array(chans).fill(0x7fff);
    for (let ch = 0; ch < numLanes; ch++) words[ch] = chance(0.9) ? ri(0, nPats - 1) : 0x7fff;
    let w0 = 0;
    if (c === nCues - 1) w0 = 0x0100;                       // HALT
    else if (chance(0.15)) w0 = 0x0200 | ri(8, 40);          // pattern length
    else if (chance(0.03)) w0 = 0x0100 | 0x40 | ri(8, 50);   // halt at x
    for (let ch = 0; ch < 16; ch++) if ((w0 >> ch) & 1) words[ch] |= 0x8000;
    for (let ch = 0; ch < chans; ch++) w16(cues, c * stride + ch * 2, words[ch]);
  }
  songs.push({ pats, cues, nPats, nCues, bpm: chance(0.25) ? ri(537, 1048) : ri(80, 200), tick: ri(3, 8),
    flags: pick([0, 0, 1, 2, 4, 8, 12, 16, 20]), gv: ri(64, 255), mv: ri(64, 255),
    tuneNote: pick([0, 0xa000, 0x5000]), tuneFreq: pick([0, 8363, 261.6255653005986, 440]) });
  if (denseSteps) songs[s].flags = (songs[s].flags & ~3) | tone;
}

// FUZZ_FX=1: a third of the sampled instruments have no volume envelope and no
// fade-out, which an effector's gate must cut, and half of those are one-shots,
// which it must not.
if (denseFx) for (const idx of sampleInsts) if (cchance(0.35)) {
  const b = rec(idx);
  b[16] &= ~0x20; b[172] = 0; b[173] &= 0xf0;
  if (cchance(0.5)) b[14] |= 3;
}
if (densePlumb) for (const idx of [...sampleInsts, ...oplInsts, ...psgInsts, ...formantInsts]) if (cchance(0.6)) rec(idx)[173] |= 0x20;
// …and two of the layered instruments begin with a layer that is soon out of
// sample, whose note's other layers a Q must find again.
if (densePlumb) {
  const b = rec(20), s = samples[3];
  w32(b, 0, s.ptr); w16(b, 4, s.len); w16(b, 6, 44100); w16(b, 8, 0);
  b[14] = (b[14] & ~7) | (cchance(0.5) ? 3 : 0);
  for (const idx of [30, 32]) { rec(idx)[4] = 20; rec(idx)[12] = 0; rec(idx)[13] = 63; }
}
if (densePlumb) for (const idx of sampleInsts) if (idx !== 20 && cchance(0.3)) {
  const b = rec(idx);
  b[173] &= ~0x10; b[182] = 0xff; b[183] = 0xff; b[251] = b[252] = 0;
  w16(b, 19, envWord({ bit7: true, loop: true, start: 0, end: 3 })); w16(b, 193, 0);
  for (let k = 0; k < 6; k++) { b[121 + 2 * k] = k & 1 ? cri(40, 255) : 255; b[122 + 2 * k] = cri(5, 40); }
}

// FUZZ_HARM=1: the song's chains are these instead (engine spec §12.4). Eight
// blocks, most with a harmonic filter — amounts from a removal to +24 dB, up to
// the 128 harmonics a payload can hold, stretched, detuned, any width, a recipe
// behind them, now and then a count that disagrees with the length — some
// with a unison whose LFOs glide at random (waveform 6) and a trim; and most
// sampled instruments, layered ones and racks name one, so that a layer's
// voice passes through its own chain and then the named instrument's.
if (denseHarm) {
  const cf = (lo, hi) => lo + (hi - lo) * crnd();
  const harm = () => {
    const n = cpick([0, 1, 2, 3, cri(1, 24), cri(1, 24), 128]);
    const recipe = Array.from({ length: cri(0, 9) }, () => cri(32, 126));
    const b = new Uint8Array(22 + 4 * n + recipe.length);
    const dv = new DataView(b.buffer);
    b[0] = cchance(0.08) ? 0x80 : 0;
    b[1] = cchance(0.5) ? 0 : cri(0, 255);
    b[4] = n;
    dv.setFloat32(8, cchance(0.1) ? cf(-1, 20) : cf(0.2, 3), true);
    dv.setFloat32(12, cchance(0.5) ? 0 : cf(0, 0.01), true);
    dv.setFloat32(16, cchance(0.5) ? 0 : cf(-1300, 1300), true);
    for (let k = 0; k < n; k++) {
      dv.setFloat32(20 + 4 * k, cchance(0.35) ? -Infinity : cchance(0.2) ? 0 : cchance(0.03) ? NaN : cf(-100, 26), true);
    }
    w16(b, 20 + 4 * n, recipe.length);
    b.set(recipe, 22 + 4 * n);
    if (cchance(0.04)) b[4] ^= 1;
    return b;
  };
  const lfo = () => { const sync = cchance(0.4);
    return { wave: cchance(0.7) ? 6 : cri(0, 5), retrigger: cchance(0.5), sync, rate: sync ? cri(1 << 16, 64 << 16) : cri(655, 12 << 16), depth: crnd() }; };
  imixSection.length = 0;
  for (let id = 1; id <= 8; id++) {
    const equipment = {};
    if (cchance(0.4)) equipment.unis = { bypass: false, folded: false, dry: 0, voices: cri(2, 8), detune: cf(0, 60), width: crnd(), spacing: 0, detuneLfo: lfo(), widthLfo: lfo() };
    if (cchance(0.5)) equipment.itrm = { bypass: false, folded: false, dry: 0, gainDb: cf(-12, 3) };
    imixSection.push(...IMX.buildImixBlock({ id, enabled: cchance(0.92), bus: cchance(0.4), order: 0, equipment,
      unknown: cchance(0.8) ? [{ fourcc: "harm", bytes: harm() }] : [] }));
  }
  for (const idx of [...sampleInsts, 30, 31, 32, 33, 40, 41, ...oplInsts, ...formantInsts]) rec(idx)[255] = cchance(0.75) ? cri(1, 8) : 0;
}

// ── assemble ──
const LEVEL = process.env.TAUD_GZIP_LEVEL === undefined ? 6 : +process.env.TAUD_GZIP_LEVEL;
const imageComp = gzipSync(image, { mtime: 0, level: LEVEL });
const header = new Uint8Array(32);
header.set([0x1f, 0x54, 0x53, 0x56, 0x4d, 0x61, 0x75, 0x64]);
header[8] = fmtVer | (lanes64 ? 0x20 : 0);
header[9] = songs.length;
w32(header, 10, imageComp.length);
const sig = "taudplay-fuzz ";
for (let i = 0; i < 14; i++) header[18 + i] = sig.charCodeAt(i);

const tableOff = 32 + imageComp.length;
const table = new Uint8Array(songs.length * 32);
const songBlobs = [];
let off = tableOff + table.length;
songs.forEach((s, i) => {
  const patBin = new Uint8Array(s.nPats * ROWS * cellBytes);
  s.pats.forEach((p, k) => patBin.set(p, k * ROWS * cellBytes));
  const pc = gzipSync(patBin, { mtime: 0, level: LEVEL });
  const cc = gzipSync(s.cues, { mtime: 0, level: LEVEL });
  const e = i * 32;
  w32(table, e, off);
  table[e + 4] = numLanes;
  w16(table, e + 5, s.nPats);
  const bpmStored = s.bpm - 25;
  table[e + 7] = bpmStored & 0xff;
  table[e + 8] = s.tick | ((bpmStored >> 8) & 1) << 7;
  w16(table, e + 9, s.tuneNote);
  new DataView(table.buffer).setFloat32(e + 11, s.tuneFreq, true);
  table[e + 15] = s.flags;
  table[e + 16] = s.gv;
  table[e + 17] = s.mv;
  w32(table, e + 18, pc.length);
  w32(table, e + 22, cc.length);
  w16(table, e + 26, s.nCues);
  table[e + 28] = surround | ((bpmStored >> 9) & 1) << 7;
  songBlobs.push(pc, cc);
  off += pc.length + cc.length;
});

// Project data: PNam, xHDR, Ixmp, sMst.
const sections = [];
const sec = (fc, payload) => {
  const h = new Uint8Array(8);
  for (let i = 0; i < 4; i++) h[i] = fc.charCodeAt(i);
  w32(h, 4, payload.length);
  sections.push(h, payload);
};
sec("PNam", new TextEncoder().encode(`fuzz ${seedArg}\0`));
if (lanes64) sec("xHDR", Uint8Array.from([1]));
if (ixmp.length) {
  const bytes = [];
  for (const e of ixmp) { bytes.push(e.inst & 0xff, e.count & 0xff, (e.count >>> 8) & 0xff, ((e.inst >>> 8) & 3) | (e.mode << 2), ...e.bytes); }
  sec("Ixmp", Uint8Array.from(bytes));
}
if (chance(0.6)) {
  const blk = new Uint8Array(160);
  const dv = new DataView(blk.buffer);
  const f = (o, v) => dv.setFloat32(o, v, true);
  blk[0] = 1; blk[1] = 1;
  f(4, (rnd() - 0.5) * 12);
  blk[8] = (chance(0.5) ? 1 : 0) | (chance(0.5) ? 2 : 0); f(12, ri(10, 300));
  blk[16] = chance(0.6) ? 1 : 0;
  for (let b = 0; b < 4; b++) {
    const o = 20 + b * 16;
    blk[o] = chance(0.7) ? 1 : 0; blk[o + 1] = ri(0, 2);
    f(o + 4, ri(40, 12000)); f(o + 8, (rnd() - 0.5) * 24); f(o + 12, 0.3 + rnd() * 3);
  }
  blk[84] = (chance(0.6) ? 1 : 0) | (chance(0.5) ? 2 : 0);
  f(88, -ri(3, 30)); f(92, 1 + rnd() * 6); f(96, 1 + rnd() * 40); f(100, 20 + rnd() * 400); f(104, rnd() * 10); f(108, rnd() * 6);
  blk[112] = chance(0.5) ? 1 : 0; f(116, rnd() * 2);
  blk[120] = (chance(0.6) ? 1 : 0) | (chance(0.5) ? 2 : 0); f(124, -rnd() * 6); f(128, 10 + rnd() * 200);
  f(132, (rnd() - 0.5) * 6);
  const payload = new Uint8Array(5 + 160);
  payload[0] = 0; w32(payload, 1, 160); payload.set(blk, 5);
  sec("sMst", payload);
}
if (imixSection.length) sec("IMix", Uint8Array.from(imixSection));

// ── lyric instruments (ILyr) ──
// Drawn last, so the rest of a seed's song is what it was before lyrics.
// FUZZ_LYRIC=0 leaves them out, FUZZ_LYRIC=1 always has them. Entries go to
// formant instruments mostly, now and then to another kind (ignored); recipes
// repeat a consonant (the first wins) and leave some unread (the generator);
// a second entry for an instrument, an empty one, a short one and a
// truncated tail are all dropped by a reader.
if (process.env.FUZZ_LYRIC !== "0" && chance(process.env.FUZZ_LYRIC ? 1 : 0.6)) {
  const bytes = [];
  const targets = [...formantInsts, ...formantInsts, ...formantInsts, pick(sampleInsts), pick(oplInsts)];
  const syllable = () => ({
    front: ri(0, 255), open: ri(0, 255), round: ri(0, 255),
    vowel: chance(0.85), nasal: chance(0.2),
    gr: (chance(0.5) ? ri(0, 7) : 0) | (ri(0, 3) << 3) | (ri(0, 3) << 5) | (chance(0.3) ? 0x80 : 0),
    cons: [pick(CONS_IDS), pick(CONS_IDS), pick(CONS_IDS)],
    timing: [0, 0, 0, 0].map(() => pick([128, ri(64, 192), ri(0, 255)])),
  });
  const recipe = () => {
    const ns = samples[ri(0, samples.length - 1)];
    return {
      cons: pick(CONS_IDS), ptr: ns.ptr, len: ns.len, offset: chance(0.5) ? 0 : ri(0, ns.len),
      rate: chance(0.1) ? 0 : ri(2000, 48000), tilt: chance(0.5) ? 0 : ri(-128, 127), gain: chance(0.5) ? 0 : ri(0, 255),
    };
  };
  const n = ri(2, 6);
  for (let k = 0; k < n; k++) {
    const entry = {
      instId: pick(targets),
      syllables: Array.from({ length: pick([1, 2, ri(3, 12)]) }, syllable),
      recipes: Array.from({ length: ri(0, 5) }, recipe),
    };
    const b = LYR.buildLyricEntry(entry);
    if (chance(0.08)) { b[6] = 0; b[7] = 0; }                     // no syllable: invalid
    else if (chance(0.06)) { b[6] = 0xff; b[7] = 0x00; }          // more syllables than bytes
    bytes.push(...b);
  }
  if (chance(0.1)) bytes.push(...[ri(0, 255), 0, ri(1, 255), 0, 0, 0]);   // truncated tail
  sec("ILyr", Uint8Array.from(bytes));
}

// ── pitch extensions (IPit, file format §9.18) ──
// Drawn after everything else, so the rest of a seed's song is what it was
// before them. FUZZ_IPIT=0 leaves them out, FUZZ_IPIT=1 always has them. An
// entry gives a sample instrument its base fields (sample detune, pitch-pan
// centre) and its Ixmp patches' ranges and detunes, an OPL instrument its
// rhythm partner, a formant one its reference note (lyrics included), a
// layered table or a rack its entries' detunes and ranges. A delta byte is
// mostly a fraction (the cell's sixteenths meet the ranges' edges), now and
// then sixteen octaves up or down (a layer or an operator out of a note
// value's range: voice.pitchExcess). Some guards are wrong, some groups do
// not fit the instrument (both ignored whole), a later entry for an
// instrument replaces the earlier, and a reserved flag or a cut-off group
// ends the read.
if (process.env.FUZZ_IPIT !== "0" && chance(process.env.FUZZ_IPIT || denseVols ? 1 : 0.5)) {
  const crc16 = (crc, bytes) => {
    for (const x of bytes) {
      crc ^= x << 8;
      for (let k = 0; k < 8; k++) crc = ((crc & 0x8000) !== 0 ? (crc << 1) ^ 0x1021 : crc << 1) & 0xffff;
    }
    return crc;
  };
  const le = (w) => [w & 0xff, (w >>> 8) & 0xff];
  const word = (b, o) => b[o] | (b[o + 1] << 8);
  const delta = () => (chance(0.08) ? pick([0x10, 0xf0, 0x10 | ri(0, 15), 0xf0 | ri(0, 15)]) : 0) | (chance(0.85) ? ri(0, 15) : 0);
  const entry = (id, flags, guard, groups) => {
    const out = [id & 0xff, flags | ((id >>> 8) & 3), ...le(guard)];
    return out.concat(...groups);
  };
  const bytes = [];
  const baseOf = (idx, kindWord) => {
    const b = rec(idx);
    return { crc: crc16(0xffff, [...le(word(b, 184)), ...le(word(b, 178)), ...le(kindWord)]),
      group: [delta(), delta(), delta()] };
  };
  const targets = [];
  for (const idx of sampleInsts.slice(0, 12)) if (chance(0.6)) targets.push(idx);
  for (const idx of [...oplInsts, ...formantInsts]) if (chance(0.5)) targets.push(idx);
  for (const idx of [30, 31, 32, 33, 40, 41, 42, 43]) if (chance(0.6) || denseVols) targets.push(idx);
  for (const idx of targets) {
    const b = rec(idx);
    const isTable = (idx >= 30 && idx < 34) || (idx >= 40 && idx < 44);
    let flags = 0, crc = 0xffff;
    const groups = [];
    if (isTable) {
      // The entries the engine reads: the count byte's, a rack's at most 16,
      // as many as fit the record.
      let n = b[1];
      if (idx >= 40) n = Math.min(n, 16);
      n = Math.min(n, Math.floor((256 - 4) / 10));
      if (!denseVols || cchance(0.7)) {
        const raw = [];
        for (let k = 0; k < n; k++) raw.push(...b.subarray(4 + k * 10 + 2, 4 + k * 10 + 8));
        crc = crc16(crc, raw);
        flags |= 0x08;
        const tn = chance(0.05) ? n + 1 : n;   // a count that does not fit: ignored
        const g = [tn];
        for (let k = 0; k < tn; k++) g.push(delta(), delta(), delta());
        groups.push(g);
      }
      // The volume ranges' last bits, a group of their own.
      if (denseVols && cchance(0.9)) {
        const raw = [], vn = cchance(0.1) ? n + 1 : n;     // one more, guarded as the engine would read it
        for (let k = 0; k < n; k++) raw.push(b[4 + k * 10 + 8] & 0x3f, b[4 + k * 10 + 9] & 0x3f);
        crc = crc16(crc, vn > n ? [...raw, 0, 0] : raw);
        flags |= 0x20;
        groups.push([vn, ...Array.from({ length: vn }, (_, k) => tableVols.get(idx)[k] ?? 0)]);
      }
    } else {
      const kindWord = oplInsts.includes(idx) ? word(b, 197 + 4) : formantInsts.includes(idx) ? word(b, 197 + 7) : 0;
      if (!ixmp.some((e) => e.inst === idx) || chance(0.6)) {
        const base = baseOf(idx, kindWord);
        crc = base.crc;
        flags |= 0x04;
        groups.push(base.group);
      }
      const ix = ixmp.find((e) => e.inst === idx);
      if (ix && chance(0.8)) {
        for (const [ps, pe, det] of ix.pitch) crc = crc16(crc, [...le(ps), ...le(pe), ...le(det)]);
        flags |= 0x10;
        const pn = chance(0.05) ? ix.count + 1 : ix.count;
        const g = [pn & 0xff, pn >>> 8];
        for (let k = 0; k < pn; k++) g.push(delta(), delta(), delta());
        groups.push(g);
      }
    }
    if (flags === 0) continue;
    if (chance(0.12)) crc ^= 1 << ri(0, 15);   // a stale guard
    bytes.push(...entry(idx, flags, crc, groups));
  }
  if (chance(0.15) && bytes.length) bytes.push(...entry(pick(sampleInsts), 0x04, 0, [[1, 2, 3]]));   // replaces, guard wrong
  if (chance(0.08)) bytes.push(...entry(pick(sampleInsts), 0x44, 0, [[0, 0, 0]]));   // reserved flag: the read ends
  if (chance(0.08)) bytes.push(...entry(pick(sampleInsts), 0x10, 0, [[5, 0, 1, 2]]));   // a group cut off
  // A volume group on an instrument that is no table; then, one or the other, a
  // reserved flag and a volume group cut off. Both end the read: the entry after
  // them, right in itself and fifteen sixteenths up, must not be taken.
  if (denseVols) {
    if (cchance(0.2)) bytes.push(...entry(cri(1, 10), 0x20, crc16(0xffff, [0, 63]), [[1, 5]]));
    const idx = cri(1, 10), b = rec(idx);
    const after = entry(idx, 0x04, crc16(0xffff, [...le(word(b, 184)), ...le(word(b, 178)), 0, 0]), [[0x0f, 0, 0]]);
    if (cchance(0.3)) bytes.push(...entry(30, 0x40, 0, []), ...after);
    else if (cchance(0.4)) bytes.push(...entry(30, 0x20, 0, [[200]]), ...after);
  }
  sec("IPit", Uint8Array.from(bytes));
}

// ── lane controllers (IMod, file format §9.25) and release triggers (IRel) ──
// FUZZ_CTL=1 only. Conditions and routes over whole and partial pitch and
// volume ranges, triggers, a kind and a source no reader knows; a tenth of the
// guards wrong, an instrument named twice, now and then a reserved bit or a
// cut-off entry that ends the read.
if (denseCtl) {
  const names = Array.from({ length: 200 }, (_, i) => (i === 0 ? "" : `i${i}`));
  sec("INam", new TextEncoder().encode(names.join("\x1e")));
  const crc = (s) => {
    let c = 0xffff;
    for (const x of new TextEncoder().encode(s)) {
      c ^= x << 8;
      for (let k = 0; k < 8; k++) c = ((c & 0x8000) !== 0 ? (c << 1) ^ 0x1021 : c << 1) & 0xffff;
    }
    return c;
  };
  const le = (w) => [w & 0xff, (w >>> 8) & 0xff];
  const amount = (kind) => ({ 1: () => cri(-2400, 2400), 2: () => cri(-200, 200), 3: () => cri(-600, 120), 4: () => cri(-1000, 1000),
    5: () => cri(-9600, 9600), 6: () => cri(-200, 400), 7: () => cri(-1200, 1200) }[kind] ?? (() => 0))() & 0xffff;
  const item = () => {
    const cond = cchance(0.4), kind = cond ? 0 : cchance(0.04) ? cri(8, 20) : cri(1, 7);
    const trigger = cond && cchance(0.25);
    const src = cchance(0.03) ? cri(6, 100) : cchance(0.35) ? 4 : cri(0, 5);
    const lo = cpick([0, 0, 1, 64, cri(0, 127)]);
    const nLo = cchance(0.6) ? 0 : cri(0x3000, 0x6000), vLo = cchance(0.7) ? 0 : cri(0, 40);
    const vols = denseVols && cchance(0.7) ? volRange() : null;    // whole volumes: byte 5 bit 0
    return [kind, src | (trigger ? 0x80 : 0), cond ? lo : cri(0, 15), cond ? cpick([127, cri(lo, 127), 63 < lo ? 127 : 63]) : 0,
      cpick([0, 0, 0, 64, 127, cri(0, 127)]), vols ? 1 : 0, ...le(cond ? 0 : amount(kind)),
      ...le(kind === 2 ? cpick([0, cri(1, 4000)]) : trigger ? cpick([0, cri(0x3000, 0x7000)]) : 0),
      ...le(nLo), ...le(nLo === 0 && cchance(0.8) ? 0xffff : cri(nLo, 0x7000)),
      ...(vols ?? [vLo, cchance(0.7) ? 63 : cri(vLo, 63)])];
  };
  const entry = (id, n, guard, version = 0) => [...le(id), ...le(guard), version, 0, ...le(n), ...Array.from({ length: n }, item).flat()];
  const bytes = [];
  for (const id of [...sampleInsts, 30, 31, 34, 40, ...oplInsts.slice(0, 1), ...formantInsts.slice(0, 1)]) {
    if (cchance(0.25)) continue;
    bytes.push(...entry(id, cri(1, 6), crc(`i${id}`) ^ (cchance(0.1) ? 1 << cri(0, 15) : 0)));
    if (cchance(0.05)) bytes.push(...entry(id, 2, crc(`i${id}`)));
  }
  const tail = crnd();
  if (tail < 0.1) bytes.push(...entry(sampleInsts[0], 1, crc(`i${sampleInsts[0]}`), 1));
  else if (tail < 0.2) bytes.push(...entry(sampleInsts[0] | 0x400, 1, 0));
  else if (tail < 0.3) bytes.push(...entry(sampleInsts[0], 3, 0).slice(0, cri(1, 40)));
  sec("IMod", Uint8Array.from(bytes));
  // Every other instrument lets go into a sampled or a layered one.
  const rel = [], used = new Set();
  for (const id of [...sampleInsts, 30, 31]) if (cchance(0.4)) used.add(id);
  const targets = [...sampleInsts, 32, 33, ...(denseNumbers ? [40, 41, 42, 43] : [])].filter((id) => !used.has(id));
  if (targets.length) for (const id of used) {
    const to = cpick(targets);
    rel.push(...le(id), ...le(to), ...le(cri(0, 3)), ...le(cpick([0, cri(0, 3000)])), ...le(crc(`i${id}\x1ei${to}`)), 0, 0);
  }
  if (rel.length) sec("IRel", Uint8Array.from(rel));
}

// ── sample loop lists (ILup, file format §9.23) ──
// FUZZ_LOOPS=1 only. Up to eight loops an entry, forward and ping-pong, held,
// after release and always, repeated or endless, crossfaded linearly and at
// equal power (longer than the loop or than what lies before it among them), a
// length past sixteen bits now and then; some guards wrong, some loops that do
// not end after their start, an entry given twice, and at the end a reserved
// bit, a later version or a cut-off entry, which end the read.
if (denseLoops) {
  const le = (v, n) => Array.from({ length: n }, (_, k) => Math.floor(v / 2 ** (8 * k)) & 0xff);
  const guard = ([ptr, len, play, ls, lend, mode]) => {
    let c = 0xffff;
    for (const x of [...le(ptr, 4), ...le(len, 2), ...le(play, 2), ...le(ls, 2), ...le(lend, 2), mode & 7]) {
      c ^= x << 8;
      for (let k = 0; k < 8; k++) c = ((c & 0x8000) !== 0 ? (c << 1) ^ 0x1021 : c << 1) & 0xffff;
    }
    return c;
  };
  const entry = (id, patch, f, version = 0, bits = 0) => {
    const length = cchance(0.1) ? cri(65536, 90000) : f[1];
    const n = cpick([0, 1, 1, 2, 2, 2, 3, cri(1, 8)]);
    const out = [...le(id, 2), ...le(patch, 2), ...le(guard(f) ^ (cchance(0.07) ? 1 << cri(0, 15) : 0), 2), version, n,
      ...le(length, 4), ...le(cchance(0.2) ? cri(0, f[1] >> 1) : 0, 4)];
    for (let k = 0; k < n; k++) {
      const a = cri(0, f[1] - 2), b = cchance(0.02) ? a : cri(a + 1, cchance(0.5) ? Math.min(f[1], a + 300) : f[1]);
      out.push(...le(a, 4), ...le(b, 4), cri(1, 2) | (cri(0, 2) << 2) | (cchance(0.5) ? 0x10 : 0) | bits,
        cpick([0, 0, 1, 2, cri(0, 40)]), ...le(cpick([0, cri(1, 40), cri(1, 400), 0xffff]), 2));
    }
    return out;
  };
  const bytes = [];
  const word = (b, o) => b[o] | (b[o + 1] << 8);
  for (const id of sampleInsts) {
    const b = rec(id), f = [word(b, 0) + word(b, 2) * 65536, word(b, 4), word(b, 8), word(b, 10), word(b, 12), b[14]];
    if (cchance(0.8)) bytes.push(...entry(id, 0xffff, f));
    if (cchance(0.05)) bytes.push(...entry(id, 0xffff, f));
    const e = ixmp.find((x) => x.inst === id);
    if (e) e.smp.forEach((g, k) => { if (cchance(0.7)) bytes.push(...entry(id, k, g)); });
  }
  const tail = crnd(), last = [16, 64, 0, 0, 64, 0];
  if (tail < 0.1) bytes.push(...entry(1, 0, last, 1));
  else if (tail < 0.2) bytes.push(...entry(1, 0, last, 0, 0x20));
  else if (tail < 0.3) bytes.push(...entry(1, 0, last).slice(0, cri(1, 15)));
  sec("ILup", Uint8Array.from(bytes));
}

// ── effectors (PEfc, file format §9.26) ──
// FUZZ_FX=1 only. Ten letters, each with any of the blocks: chords for every
// note, for a degree and for a key, even steps and polyrhythms with typed cells,
// the dice, echoes, and controls on everything they can move, along every curve
// and wearing off. Now and then a block of no known name or of a later version,
// one that must be understood and one that need not; a block twice; a byte
// changed; a letter twice, one that is none, a later version of an entry; and at
// the end an entry cut short.
if (denseFx) {
  const le = (v, n) => Array.from({ length: n }, (_, k) => Math.floor(v / 2 ** (8 * k)) & 0xff);
  const fix = (x) => le(Math.round(x * 65536), 4);
  const block = (name, flags, body, version = 0, must = cri(0, 1)) =>
    [...[...name].map((c) => c.charCodeAt(0)), ...le(4 + body.length, 4), version, must, ...le(flags, 2), ...body];
  const bit = (p) => (cchance(p) ? 1 : 0);
  const clock = (ms, ticks, rows) => {
    const unit = cri(0, 2);
    return { unit, num: unit === 2 ? cri(...ms) : unit === 1 ? cri(...ticks) : cri(...rows), den: unit === 2 ? 1 : cri(1, 4) };
  };
  const cell = (row, step) => {
    let mask = 0;
    for (let k = 0; k < 10; k++) mask |= bit(0.4) << k;
    return [row, step, ...le(mask, 2), cpick([0, 1, 2, 3, 7, 0xfd, 0xfe, 0xfe, 0xff]), cri(-2, 2) & 0xff, cri(-9, 9) & 0xff, cri(0, 255), cri(0, 255),
      cri(1, 100), cri(-60, 90) & 0xff, cri(0, 100), ...le(cri(-99, 99), 2), cri(0, 100), 0];
  };
  const SCALES = [[65536, 12], [65536, 31], [103872, 13], [65536, 0], [0, 5]];
  const scale = () => {
    const [period, n] = cpick(SCALES);
    return block("scal", 0, [...le(period, 4), ...le(n, 2), 0, 0,
      ...Array.from({ length: n }, (_, k) => le(Math.round((k * (period || 65536)) / n) + (k ? cri(-300, 300) : 0), 4)).flat()]);
  };
  // What a control moves, from and to where: the note, then the player's knobs.
  const TARGETS = [[1, -2400, 2400], [2, 0, 200], [3, -128, 128], [4, -9000, 4000], [5, -200, 600], [8, -9, 14], [9, -2, 2], [10, 0, 6], [11, 0, 6],
    [16, 0, 6], [17, 1, 4], [18, 20, 500], [19, 5, 100], [20, 20, 80], [21, -90, 90], [22, 0, 100], [23, 0, 100], [24, 0, 200], [25, 10, 100],
    [28, 0, 100], [29, 0, 8], [30, 10, 95], [31, -700, 1200]];
  const LENGTHS = [[16, 0, 6], [17, 1, 4], [17, 1, 4]];     // …which say how long a cycle left to them is
  const SHAPES = [...LENGTHS, [10, 0, 6], [10, 0, 6]];
  const args = () => {
    const n = cri(0, 4), out = [cri(0, 4), n, 0, 0];
    for (let i = 0; i < n; i++) {
      const [t, lo, hi] = cchance(0.45) ? TARGETS[cri(0, 4)] : cpick(cchance(0.35) ? SHAPES : TARGETS), g = () => cpick([1, 0.5, 2, 3, 0]);
      const [a, b] = cpick([[0, 1], [0, 1], [0.25, 0.6], [1, 0], [0.5, 0.5]]);
      out.push(...le(t, 2), ...le(cchance(0.04) ? 1 : 0, 2), bit(0.4), cri(0, 3), cri(0, 3), 0, ...fix(g()),
        ...fix(a), ...fix(b), ...fix(lo + (hi - lo) * crnd()), ...fix(lo + (hi - lo) * crnd()),
        ...fix(g()), ...fix(cpick([0, cri(0, 9)])), ...fix(cpick([0, 0, cri(1, 60), crnd() * 9])));
    }
    return block("args", 0, out);
  };
  const chord = () => {
    const scopes = [0, ...(cchance(0.5) ? [1, 1] : []), ...(cchance(0.5) ? [2] : [])], out = [cchance(0.5) ? cri(1, 4) : 0, scopes.length, 0, 0];
    for (const scope of scopes) {
      const n = cri(0, 6);
      out.push(scope, n, ...le(cri(0, 12), 2), ...le(scope === 2 ? cpick(FX_KEYS) * 16 : 0, 4));
      for (let k = 0; k < n; k++) {
        const degrees = bit(0.4);
        out.push(bit(0.85) | degrees << 1, cri(0, 3), cri(-1, 1) & 0xff, cri(40, 255), ...le(degrees ? cri(-12, 20) : cri(-40000, 90000), 4), 1, 0, 1, 0);
      }
    }
    return block("chrd", bit(0.85) | bit(0.4) << 1, out);
  };
  const steps = () => {
    const c = clock([20, 300], [1, 9], [1, 3]), run = cchance(0.3), n = run ? 10 : cri(0, 5);
    // A run of them: holds after notes, each at any moment, so that some overtake.
    const typed = Array.from({ length: n }, (_, k) => {
      const x = cell(0, run ? k : cri(0, 9));
      if (run) { x[2] |= 0x81; x[4] = k % 3 === 0 ? cri(0, 2) : cpick([0xfe, 0xfe, 0, 0xff]); x[10] = cri(-90, 95) & 0xff; }
      return x;
    });
    return block("step", bit(0.85) | bit(0.85) << 1 | bit(0.25) << 2, [cchance(0.25) ? 3 : cri(0, 6), cri(1, 3), cchance(0.4) ? 0 : cri(1, 12), cri(5, 100),
      ...le(cpick([32768, 39000, 43690, cri(0, 65535)]), 2), ...le(c.num, 2), ...le(c.den, 2), c.unit, cpick([0, 0, -45, 70]) & 0xff,
      cri(0, 3), cri(0, 100), cri(0, 3), cri(0, 100), ...le(n, 2), 0, 0, ...typed.flat()]);
  };
  const poly = () => {
    const c = clock([300, 2000], [8, 90], [2, 12]), n = cri(1, 4), layers = [], cells = [];
    for (let i = 0; i < n; i++) {
      const beats = cri(1, 9);
      layers.push(bit(0.9), beats, cri(0, beats), cri(0, 9), cpick([0, 1, 2, 5, 0xff, 0xfc, 0xfc, 0xfb]), cri(-1, 1) & 0xff, cri(100, 255), cri(0, 255),
        ...le(cpick([32768, 39000, 49152]), 2), cri(-40, 60) & 0xff, cpick([0, 0, 6, -11, 33]) & 0xff,
        ...le(cchance(0.3) ? 1 << cri(0, beats - 1) : 0, 4), ...le(cri(0, 511), 4));
      if (cchance(0.4)) cells.push(cell(i, cri(0, beats - 1)));
    }
    return block("poly", bit(0.6), [c.unit, n, ...le(c.num, 2), ...le(c.den, 2), ...le(cells.length, 2), ...layers, ...cells.flat()]);
  };
  const dice = () => block("dice", bit(0.8) | bit(0.4) << 1 | bit(0.7) << 2, [cchance(0.5) ? 100 : cri(30, 100), 0, 0, 0, ...le(cri(0, 0x7fffffff), 4),
    ...[[0, 3], [0, 1], [0, 3], [0, 60], [0, 200], [0, 90], [0, 60], [0, 40]].map(([lo, hi]) => le(cchance(0.4) ? 0 : cri(lo, hi), 2)).flat()]);
  const echo = () => {
    const c = clock([60, 500], [1, 9], [1, 3]);
    return block("echo", bit(0.8) | bit(0.5) << 1, [cri(0, 100), cri(0, 6), cri(20, 95), c.unit, ...le(c.num, 2), ...le(c.den, 2), ...le(cpick([0, 0, 700, -100]), 2), 0, 0]);
  };
  const effector = (letter, version = 1) => {
    const blocks = [block("name", 0, [...`fx ${letter}`].map((c) => c.charCodeAt(0)))];
    for (const [make, share] of [[scale, 0.8], [args, 0.8], [chord, 0.75], [steps, 0.75], [poly, 0.4], [dice, 0.5], [echo, 0.35]]) {
      if (cchance(share) && !(letter >= 0x67 && (make === chord || make === steps))) blocks.push(make());
    }
    if (cchance(0.05)) blocks.push(cpick(blocks));
    if (cchance(0.08)) blocks.splice(cri(0, blocks.length), 0, block(cpick(["wild", "echo"]), 0, [1, 2, 3], 1, bit(0.4)));
    const out = [0, 0, 0, 0, version, letter, 0, 0, ...blocks.flat()];
    out.splice(0, 4, ...le(out.length, 4));
    if (cchance(0.05)) out[cri(6, out.length - 1)] ^= 1 << cri(0, 7);
    return out;
  };
  const bytes = [];
  for (let k = 0; k < 10; k++) {
    if (cchance(0.12)) continue;
    bytes.push(...effector(0x61 + k, cchance(0.03) ? 2 : 1));
    if (cchance(0.05)) bytes.push(...effector(0x61 + k));
    if (cchance(0.05)) bytes.push(...effector(0x41 + k));
  }
  if (cchance(0.2)) bytes.push(...effector(0x7a).slice(0, cri(1, 60)));
  sec("PEfc", Uint8Array.from(bytes));
}
const projHeader = new Uint8Array(16);
projHeader.set([0x1e, 0x54, 0x61, 0x75, 0x64, 0x50, 0x72, 0x4a]);
const projOff = off;
w32(header, 14, projOff);

const parts = [header, imageComp, table, ...songBlobs, projHeader, ...sections];
const total = parts.reduce((n, p) => n + p.length, 0);
const file = new Uint8Array(total);
let o = 0;
for (const p of parts) { file.set(p, o); o += p.length; }
writeFileSync(out, file);
console.error(`fuzz ${seedArg}: v${fmtVer} ${lanes64 ? "64-lane" : "32-lane"} surround=${surround} lanes=${numLanes} songs=${songs.length} ${file.length} bytes`);
