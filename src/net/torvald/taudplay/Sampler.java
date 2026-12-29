/*
 * Sample fetch + interpolators + anti-click ramps — port of sampler.js
 * (taudplay-c sampler.c).
 *
 * Copyright (C) 2026 CuriousTorvald. Licensed under the GNU Lesser General
 * Public License version 3 or later — see COPYING.LESSER.
 */
package net.torvald.taudplay;

import static net.torvald.taudplay.C.*;

final class Sampler {
    private Sampler() {}

    private static final int FUNK_XFADE_SAMPLES = 64;

    /* The NES DPCM counter an interpolation reads: the voice's own (left) or
     * its right channel's — the C passes a pointer. */
    private static final int LEFT = 0, RIGHT = 1;
    private static int dpcmGet(Voice v, int side) { return side == LEFT ? v.nesDpcmCounter : v.right.nesDpcmCounter; }
    private static void dpcmSet(Voice v, int side, int x) { if (side == LEFT) v.nesDpcmCounter = x; else v.right.nesDpcmCounter = x; }

    static double computePlaybackRate(Engine e, Voice v, double noteVal, double tuningRatio) {
        return ((double) v.activeSamplingRate / e.rate) *
               JsMath.pow(2.0, (noteVal - MIDDLE_C + v.activeSampleDetune + v.pitchExcess) / 4096.0) *
               tuningRatio;
    }

    /** The pool byte at `i` with S $Fxxx's own mask applied. */
    private static int poolByte(Engine e, Inst inst, int i, int binMax, long basePtr, int ls, int le) {
        long p = basePtr + i;
        int b = e.poolAt(p < binMax ? p : binMax);
        if (inst.invertMaskLen != 0 && le > ls && i >= ls && i < le && inst.invertBit(i - ls, le - ls)) {
            return b ^ 0xff;
        }
        return b;
    }

    private static boolean plainFetchOnly(Voice v, Inst inst) {
        return inst.invertMaskLen == 0 &&
            ((inst.modOp == MOD_OFF && inst.modOpExt == 0) || (!inst.modOn && v.modXfade == 0));
    }

    private static double poolPoint(Engine e, int sampleLen, int binMax, long basePtr, int idx) {
        int hi = sampleLen - 1;
        int i = idx < 0 ? 0 : idx > hi ? hi : idx;
        long p = basePtr + i;
        return e.pcmU8[e.poolAt(p > binMax ? binMax : p)];
    }

    private static double readModifiedSamplePoint(Engine e, Voice v, Inst inst, int idx,
                                                  int sampleLen, int binMax, long basePtr) {
        int i0 = iclamp(idx, 0, sampleLen - 1);
        int ls = v.activeSampleLoopStart;
        int le = v.activeSampleLoopEnd;
        boolean extended = inst.modOpExt != 0;
        ModGeom g = SampleMod.resolveModGeom(v.modGeom, inst, ls, le, sampleLen);
        boolean touches = extended
            ? SampleMod.extModTouches(g, inst.modInvert, inst.modF, inst.modStepIndex, i0)
            : SampleMod.modTouches(g, inst.modInvert, i0);
        if (!g.live || !touches) {
            return e.pcmU8[poolByte(e, inst, i0, binMax, basePtr, ls, le) & 0xff];
        }
        int i = extended ? SampleMod.modAddressExt(g, i0, inst)
                         : SampleMod.modAddress(g, i0, inst.modRot, inst.modScatter, inst.modSeed);
        double b;
        {
            int bb = poolByte(e, inst, i, binMax, basePtr, ls, le);
            if (extended) {
                if (inst.modMaskLen != 0) { if (inst.modBit(i)) bb ^= 0xff; }
                bb = SampleMod.applyExtLevel(inst, bb);
            } else if (inst.modMaskLen != 0) { if (inst.modBit(i)) bb = bb ^ 0xff; }
            else if (inst.modSub != 0) bb = (bb - inst.modSub) & 0xff;
            b = bb;
        }
        if (v.modXfade > 0) {
            int j = SampleMod.modAddress(g, i0, inst.modPrevRot, inst.modPrevScatter, inst.modPrevSeed);
            int p = poolByte(e, inst, j, binMax, basePtr, ls, le);
            if (extended) p = SampleMod.applyExtLevelPrev(inst, p);
            else if (inst.modMaskLen != 0) { if (inst.modBit(j)) p = p ^ 0xff; }
            else if (inst.modPrevSub != 0) p = (p - inst.modPrevSub) & 0xff;
            double w = (double) v.modXfade / MOD_XFADE_SAMPLES;
            b = p * w + b * (1.0 - w);
        }
        return (b - 127.5) / 127.5;
    }

    private static double readSamplePoint(Engine e, Voice v, Inst inst, int idx,
                                          int sampleLen, int binMax, long basePtr) {
        if (plainFetchOnly(v, inst)) return poolPoint(e, sampleLen, binMax, basePtr, idx);
        return readModifiedSamplePoint(e, v, inst, idx, sampleLen, binMax, basePtr);
    }

    private static int pcmTo15bit(double x) {
        return (int) dmin(JsMath.round(x * 16384.0), 16383);
    }

    private static double read(boolean plain, Engine e, Voice v, Inst inst, int ix, int sampleLen, int binMax, long basePtr) {
        return plain ? poolPoint(e, sampleLen, binMax, basePtr, ix)
                     : readSamplePoint(e, v, inst, ix, sampleLen, binMax, basePtr);
    }

    /** The 4-point cubic Hermite of spec §8.3 (Catmull-Rom; Niemitalo's
     *  x-form): the segment's coefficients from the four bytes around it, the
     *  cubic evaluated term by term. The order of every operation is part of
     *  the result. */
    private static double hermite4(double ym1, double y0, double y1, double y2, double x) {
        double c1 = 0.5 * (y1 - ym1);
        double c2 = ym1 - 2.5 * y0 + 2.0 * y1 - 0.5 * y2;
        double c3 = 0.5 * (y2 - ym1) + 1.5 * (y0 - y1);
        return y0 + c1 * x + c2 * (x * x) + c3 * (x * x * x);
    }

    /** The Hermite's impulse response t samples from its centre: what one
     *  byte weighs at a position outside [i0, i0 + 1). */
    private static double hermiteKernel(double t) {
        double a = Math.abs(t);
        if (a < 1.0) return (1.5 * a - 2.5) * (a * a) + 1.0;
        if (a < 2.0) return ((-0.5 * a + 2.5) * a - 4.0) * a + 2.0;
        return 0.0;
    }

    /** Interpolate ONE channel at the voice's current position WITHOUT advancing it. */
    private static double interpolateChannel(Engine e, Voice v, Inst inst, int interpMode,
                                             int sampleLen, int binMax, long basePtr, int side) {
        int i0 = iclamp((int) dclamp(v.samplePos, -2147483648.0, 2147483647.0), 0, sampleLen - 1);
        double frac = v.samplePos - i0;
        boolean plain = plainFetchOnly(v, inst);

        switch (interpMode) {
        case INTERP_DEFAULT: {
            /* The 4-point Hermite of spec §8.3, over the bytes i0 − 1 … i0 + 2. */
            if (plain) {
                long base = basePtr + i0;
                /* The interior, which is nearly always: every tap is inside
                 * the sample and the pool, and i0 was not clamped, so frac is
                 * in [0, 1). Otherwise the paths below read the same bytes. */
                if (i0 >= HERMITE_BEHIND && i0 + HERMITE_AHEAD <= sampleLen - 1 && base + HERMITE_AHEAD <= binMax &&
                    base + HERMITE_AHEAD < e.samplePoolLen) {
                    byte[] bin = e.sampleBin;
                    int b = (int) base;
                    double[] pcm = e.pcmU8;
                    return hermite4(pcm[bin[b - 1] & 0xff], pcm[bin[b] & 0xff], pcm[bin[b + 1] & 0xff],
                                    pcm[bin[b + 2] & 0xff], frac);
                }
            }
            /* A tap off the sample reads the nearest byte it has; the
             * instrument's bytes may be modified as they are read. */
            if (frac >= 0.0 && frac < 1.0) {
                return hermite4(read(plain, e, v, inst, i0 - 1, sampleLen, binMax, basePtr),
                                read(plain, e, v, inst, i0, sampleLen, binMax, basePtr),
                                read(plain, e, v, inst, i0 + 1, sampleLen, binMax, basePtr),
                                read(plain, e, v, inst, i0 + 2, sampleLen, binMax, basePtr), frac);
            }
            /* The position itself has left the sample (a funk-repeat window
             * may reach past its end): frac is outside [0, 1), and the bytes
             * still within the kernel's two samples of it are summed by their
             * weight. Past those the voice is silent. */
            if (!(frac > -4.0 && frac < 5.0)) return 0.0; /* out of every tap's reach */
            double acc = 0.0;
            for (int j = -2; j <= 3; j++) {
                double w = hermiteKernel(frac - j);
                if (w == 0.0) continue;
                acc += read(plain, e, v, inst, i0 + j, sampleLen, binMax, basePtr) * w;
            }
            return acc;
        }
        case INTERP_SNES: {
            int oldest = pcmTo15bit(read(plain, e, v, inst, i0 - 1, sampleLen, binMax, basePtr));
            int olders = pcmTo15bit(read(plain, e, v, inst, i0, sampleLen, binMax, basePtr));
            int olds = pcmTo15bit(read(plain, e, v, inst, i0 + 1, sampleLen, binMax, basePtr));
            int news = pcmTo15bit(read(plain, e, v, inst, i0 + 2, sampleLen, binMax, basePtr));
            int offset = (int) dclamp(JsMath.trunc(frac * 256.0), 0.0, 255.0);
            int out = (Tables.SNES_GAUSS[0xff - offset] * oldest) >> 10;
            out += (Tables.SNES_GAUSS[0x1ff - offset] * olders) >> 10;
            out += (Tables.SNES_GAUSS[0x100 + offset] * olds) >> 10;
            out &= 0xffff;
            if (out >= 0x8000) out -= 0x10000;
            out += (Tables.SNES_GAUSS[offset] * news) >> 10;
            out = iclamp(out, -32768, 32767);
            return (out >> 1) / 16384.0;
        }
        case INTERP_NES_DPCM: {
            double target = read(plain, e, v, inst, i0, sampleLen, binMax, basePtr);
            int targetLevel = iclamp((int) JsMath.trunc((target + 1.0) * 63.5), 0, 127);
            int dpcm = dpcmGet(v, side);
            if (targetLevel > dpcm && dpcm <= 125) dpcm += 2;
            else if (targetLevel < dpcm && dpcm >= 2) dpcm -= 2;
            dpcmSet(v, side, dpcm);
            return (dpcm - 63.5) / 63.5;
        }
        case INTERP_NONE:
        case INTERP_A500:
        case INTERP_A1200:
        default:
            return read(plain, e, v, inst, i0, sampleLen, binMax, basePtr);
        }
    }

    private static void armFunkXfade(Voice v, int offset, double windowLen) {
        if (offset == 0) return;
        double rate = Math.abs(v.currentPlaybackRate);
        double grain = rate > 0 ? Math.floor(windowLen / rate) : FUNK_XFADE_SAMPLES;
        int len = (int) dmin(FUNK_XFADE_SAMPLES, dmax(1, grain));
        v.funkXfade = len;
        v.funkXfadeLen = len;
        v.funkXfadeOffset = offset;
    }

    private static void armModFunkXfade(Voice v, int offset, double windowLen) {
        if (offset == 0) return;
        double rate = Math.abs(v.currentPlaybackRate);
        double grain = rate > 0 ? Math.floor(windowLen / rate) : FUNK_XFADE_SAMPLES;
        int len = (int) dmin(FUNK_XFADE_SAMPLES, dmax(1, grain));
        v.modFunkXfade = len;
        v.modFunkXfadeLen = len;
        v.modFunkXfadeOffset = offset;
    }

    private static double ghostChannel(Engine e, Voice v, Inst inst, int interpMode,
                                       int sampleLen, int binMax, long basePtr, int side, int offset) {
        double keepPos = v.samplePos;
        int keepDpcm = dpcmGet(v, side);
        v.samplePos = keepPos + offset;
        double g = interpolateChannel(e, v, inst, interpMode, sampleLen, binMax, basePtr, side);
        v.samplePos = keepPos;
        dpcmSet(v, side, keepDpcm);
        return g;
    }

    /** A loop list's crossfade (§8.2 "Loop crossfades"): true while the current
     *  loop is a forward one with a crossfade and this pass will jump — its
     *  repeats not spent, no funk window moving the loop. */
    private static boolean loopXfadeLive(Voice v, Inst inst) {
        if (v.loopList == null || v.loopIdx >= v.loopList.n || v.loopLeft == 0 || v.takeInst != 0) return false;
        Loops.Loop l = v.loopList.loops[v.loopIdx];
        return l.xfade > 0 && v.forward && (v.activeLoopMode & 3) == 1 &&
            v.funkPos < 0 && v.funkWindow < 0 && !SampleMod.isExtFunkOp(inst.modOpExt);
    }

    /** The read at the voice's position with the crossfade mixed in: inside the
     *  last `xfade` frames before the loop's end, the frames one loop length
     *  back come in, linearly or at equal power, reaching them whole at the end
     *  — where the jump lands. */
    private static double loopXfadeMix(Engine e, Voice v, Inst inst, int interpMode,
                                       int sampleLen, int binMax, long basePtr, int side, double sample) {
        Loops.Loop l = v.loopList.loops[v.loopIdx];
        double x0 = (double) (l.end - l.xfade);
        if (!(v.samplePos >= x0 && v.samplePos < l.end)) return sample;
        double w = (v.samplePos - x0) / l.xfade;
        double ghost = ghostChannel(e, v, inst, interpMode, sampleLen, binMax, basePtr, side, -(l.end - l.start));
        if (l.xfadePower) return sample * sqrt(1.0 - w) + ghost * sqrt(w);
        return sample * (1.0 - w) + ghost * w;
    }

    private static void beginRampOut(Voice v, int samples) {
        if (v.rampOutSamples > 0) return;
        v.rampOutSamples = samples;
        v.rampOutGain = 1.0;
        v.rampOutStep = 1.0 / samples;
    }

    static void startRampOut(Engine e, Voice v) { beginRampOut(v, e.rampOutSamples); }
    static void startCutRamp(Engine e, Voice v) {
        v.ranOut = false;       /* cut: no Q brings it back */
        beginRampOut(v, e.attackRampSamples);
    }

    /** The playhead reached the sample's end: the voice ends, and a Q may
     *  strike it again (Tick.retriggerNote). */
    private static void runOut(Engine e, Voice v) {
        if (v.rampOutSamples > 0) return;
        v.ranOut = true;
        startRampOut(e, v);
    }

    /** A loop list's voice at its current loop's end (§8.2 "Loop lists"): true
     *  when the loop's repeats have run out and the playhead goes on past it
     *  (Loops.spent has moved the voice on); false = loop as ever. */
    private static boolean loopGoesOn(Voice v) {
        if (v.loopList == null || v.loopLeft < 0) return false;
        if (v.loopLeft > 0) { v.loopLeft--; return false; }
        Loops.spent(v);
        return true;
    }

    /** A loop list's voice at the first step after its note's release. */
    private static void loopReleaseCheck(Voice v) {
        if (v.loopList != null && v.keyOff && !v.loopReleased) Loops.release(v);
    }

    /** A ping-pong loop [start, end) turns the playhead round where it ran out,
     *  and the way it went too far is gone back on the other side: a clamp at
     *  the end would lose it at every turn, and play a short loop flat. */
    private static void pongAtEnd(Voice v, double start, double end) {
        double len = dmax(end - start, 1.0), over = v.samplePos - end;
        if (over >= 2.0 * len) over = fmod(over, 2.0 * len);
        if (over < len) { v.samplePos = end - over; v.forward = false; }
        else v.samplePos = start + (over - len);
    }

    private static void pongAtStart(Voice v, double start, double end) {
        double len = dmax(end - start, 1.0), under = start - v.samplePos;
        if (under >= 2.0 * len) under = fmod(under, 2.0 * len);
        if (under < len) { v.samplePos = start + under; v.forward = true; }
        else v.samplePos = end - (under - len);
    }

    /** The end of a pass, `over` frames gone by, at `end`: true when an
     *  instrument number has waited for it (Z $D111) and its sample plays on
     *  from there — or, having no loop, stops the voice as out of sample. */
    private static boolean passTaken(Engine e, Voice v, double over, double end) {
        if (v.takeInst == 0) return false;
        if (Row.takeWaiting(e, v, over)) return true;
        v.samplePos = dmax(end - 1.0, 0.0);
        v.ranOut = true;
        beginRampOut(v, e.attackRampSamples);   /* a stop, not a sample's own end */
        return true;
    }

    /** advanceSamplePos where there is no funk window and no extended funk:
     *  the loop is the sample's own, and this is the arithmetic below with the
     *  windows' bookkeeping left out — the path nearly every fetch takes (an
     *  FM rack's operators take it several times an output sample). */
    private static void advancePlain(Engine e, Voice v, int sampleLen, double step) {
        loopReleaseCheck(v);
        double start = v.activeSampleLoopStart;
        double end = dmax(v.activeSampleLoopEnd, 1.0);
        if (v.forward) {
            v.samplePos += step;
            int mode = ((v.activeLoopMode & 0x04) != 0 && v.keyOff) ? 0 : v.activeLoopMode & 3;
            if (mode == 1) {
                if (v.samplePos >= end && !passTaken(e, v, v.samplePos - end, end) && !loopGoesOn(v)) {
                    v.samplePos -= dmax(end - start, 1.0);
                }
            } else if (mode == 2) {
                if (v.samplePos >= end && !passTaken(e, v, v.samplePos - end, end) && !loopGoesOn(v)) {
                    pongAtEnd(v, start, end);
                }
            } else if (v.samplePos >= sampleLen && !passTaken(e, v, v.samplePos - sampleLen, sampleLen)) {
                v.samplePos = dmax(sampleLen - 1, 0.0);
                runOut(e, v);
            }
        } else {
            v.samplePos -= step;
            if (v.samplePos < start) pongAtStart(v, start, end);
        }
    }

    /** Step samplePos by `step` — the playback rate, or its share of one of an
     *  oversampled rack's sub-steps — and apply the loop/end rules. */
    private static void advanceSamplePos(Engine e, Voice v, Inst inst, int sampleLen, double step) {
        if (v.funkPos < 0 && v.funkWindow < 0 && !SampleMod.isExtFunkOp(inst.modOpExt)) {
            advancePlain(e, v, sampleLen, step);
            return;
        }
        loopReleaseCheck(v);

        boolean zWindowed = v.funkPos >= 0 || v.funkWindow >= 0;
        double zLoopStart = v.funkWindow >= 0 ? v.funkWindow : v.activeSampleLoopStart;
        double zLoopEnd = zWindowed
            ? zLoopStart + dmax(v.activeSampleLoopEnd - v.activeSampleLoopStart, 1.0)
            : dmax(v.activeSampleLoopEnd, 1.0);

        boolean extFunkLive = SampleMod.isExtFunkOp(inst.modOpExt);
        boolean extWindowed = extFunkLive && (inst.modFunkPos >= 0 || v.modFunkWindow >= 0);
        double extLoopStart = extWindowed && v.modFunkWindow >= 0
            ? v.modFunkWindow : v.activeSampleLoopStart;
        double extLoopEnd = extWindowed ? extLoopStart + dmax(inst.modFunkLen, 1.0) : zLoopEnd;

        double loopStart = extWindowed ? extLoopStart : zLoopStart;
        double loopEnd = extWindowed ? extLoopEnd : zLoopEnd;

        if (v.forward) {
            v.samplePos += step;
            int effectiveLoopMode = ((v.activeLoopMode & 0x04) != 0 && v.keyOff) ? 0 : v.activeLoopMode & 3;
            switch (effectiveLoopMode) {
            case 0:
            case 3:
                if (v.samplePos >= sampleLen && !passTaken(e, v, v.samplePos - sampleLen, sampleLen)) {
                    v.samplePos = dmax(sampleLen - 1, 0.0);
                    runOut(e, v);
                }
                break;
            case 1:
                if (v.samplePos >= loopEnd && !passTaken(e, v, v.samplePos - loopEnd, loopEnd) && !loopGoesOn(v)) {
                    double overshoot = v.samplePos - loopEnd;
                    if (extWindowed) {
                        double prevWindow = extLoopStart;
                        if (inst.modFunkPos >= 0) v.modFunkWindow = inst.modFunkPos;
                        armModFunkXfade(v, (int) (prevWindow - v.modFunkWindow), loopEnd - loopStart);
                        v.samplePos = v.modFunkWindow + overshoot;
                    } else if (zWindowed) {
                        double prevWindow = zLoopStart;
                        if (v.funkPos >= 0) v.funkWindow = v.funkPos;
                        armFunkXfade(v, (int) (prevWindow - v.funkWindow), loopEnd - loopStart);
                        v.samplePos = v.funkWindow + overshoot;
                    } else {
                        v.samplePos -= dmax(loopEnd - loopStart, 1.0);
                    }
                }
                break;
            case 2:
                if (v.samplePos >= loopEnd && !passTaken(e, v, v.samplePos - loopEnd, loopEnd) && !loopGoesOn(v)) {
                    pongAtEnd(v, loopStart, loopEnd);
                }
                break;
            }
        } else {
            v.samplePos -= step;
            if (v.samplePos < loopStart) {
                if (extWindowed) {
                    double prevWindow = extLoopStart;
                    if (inst.modFunkPos >= 0) v.modFunkWindow = inst.modFunkPos;
                    armModFunkXfade(v, (int) (prevWindow - v.modFunkWindow), loopEnd - loopStart);
                    v.samplePos = v.modFunkWindow + (loopStart - v.samplePos);
                    v.forward = true;
                } else if (zWindowed) {
                    double prevWindow = zLoopStart;
                    if (v.funkPos >= 0) v.funkWindow = v.funkPos;
                    armFunkXfade(v, (int) (prevWindow - v.funkWindow), loopEnd - loopStart);
                    v.samplePos = v.funkWindow + (loopStart - v.samplePos);
                    v.forward = true;
                } else {
                    pongAtStart(v, loopStart, loopEnd);
                }
            }
        }
    }

    static void fetchTrackerSampleStereo(Engine e, Voice v, Inst inst, int interpMode, double[] out) {
        int binMax = SAMPLE_BIN_TOTAL - 1;
        if (inst.index == 0) { out[0] = 0.0; out[1] = 0.0; return; }
        int sampleLen = imax(v.activeSampleLength, 1);
        out[0] = interpolateChannel(e, v, inst, interpMode, sampleLen, binMax, v.activeSamplePtr, LEFT);
        out[1] = interpolateChannel(e, v, inst, interpMode, sampleLen, binMax, v.activeChanPtr2, RIGHT);
        if (loopXfadeLive(v, inst)) {
            out[0] = loopXfadeMix(e, v, inst, interpMode, sampleLen, binMax, v.activeSamplePtr, LEFT, out[0]);
            out[1] = loopXfadeMix(e, v, inst, interpMode, sampleLen, binMax, v.activeChanPtr2, RIGHT, out[1]);
        }
        if (v.funkXfade > 0) {
            double w = (double) v.funkXfade / v.funkXfadeLen;
            out[0] = ghostChannel(e, v, inst, interpMode, sampleLen, binMax, v.activeSamplePtr,
                                  LEFT, v.funkXfadeOffset) * w + out[0] * (1.0 - w);
            out[1] = ghostChannel(e, v, inst, interpMode, sampleLen, binMax, v.activeChanPtr2,
                                  RIGHT, v.funkXfadeOffset) * w + out[1] * (1.0 - w);
            v.funkXfade--;
        }
        if (v.modFunkXfade > 0) {
            double w = (double) v.modFunkXfade / v.modFunkXfadeLen;
            out[0] = ghostChannel(e, v, inst, interpMode, sampleLen, binMax, v.activeSamplePtr,
                                  LEFT, v.modFunkXfadeOffset) * w + out[0] * (1.0 - w);
            out[1] = ghostChannel(e, v, inst, interpMode, sampleLen, binMax, v.activeChanPtr2,
                                  RIGHT, v.modFunkXfadeOffset) * w + out[1] * (1.0 - w);
            v.modFunkXfade--;
        }
        if (v.modXfade > 0) v.modXfade--;
        if (v.rampOutSamples <= 0) advanceSamplePos(e, v, inst, sampleLen, v.currentPlaybackRate);
    }

    /** The read position a phase-modulated fetch lands on. */
    private static double wrapReadPos(Voice v, double pos, int sampleLen) {
        int mode = v.activeLoopMode & 3;
        int ls = v.activeSampleLoopStart;
        int le = v.activeSampleLoopEnd;
        if ((mode == 1 || mode == 2) && le > ls) {
            int span = le - ls;
            double p = (pos - ls) % span;
            if (p < 0) p += span;
            return ls + p;
        }
        return dmin(dmax(pos, 0), sampleLen - 1);
    }

    static double fetchTrackerSample(Engine e, Voice v, Inst inst, int interpMode, double posOffset) {
        int binMax = SAMPLE_BIN_TOTAL - 1;
        if (inst.index == 0) return 0.0;

        int sampleLen = imax(v.activeSampleLength, 1);
        double keepPos = v.samplePos;
        if (posOffset != 0) v.samplePos = wrapReadPos(v, keepPos + posOffset, sampleLen);
        double sample = interpolateChannel(e, v, inst, interpMode, sampleLen, binMax, v.activeSamplePtr, LEFT);
        if (loopXfadeLive(v, inst)) {
            sample = loopXfadeMix(e, v, inst, interpMode, sampleLen, binMax, v.activeSamplePtr, LEFT, sample);
        }
        if (v.funkXfade > 0) {
            double w = (double) v.funkXfade / v.funkXfadeLen;
            sample = ghostChannel(e, v, inst, interpMode, sampleLen, binMax, v.activeSamplePtr,
                                  LEFT, v.funkXfadeOffset) * w + sample * (1.0 - w);
            v.funkXfade--;
        }
        if (v.modFunkXfade > 0) {
            double w = (double) v.modFunkXfade / v.modFunkXfadeLen;
            sample = ghostChannel(e, v, inst, interpMode, sampleLen, binMax, v.activeSamplePtr,
                                  LEFT, v.modFunkXfadeOffset) * w + sample * (1.0 - w);
            v.modFunkXfade--;
        }
        if (posOffset != 0) v.samplePos = keepPos;

        if (v.modXfade > 0) v.modXfade--;
        if (v.rampOutSamples > 0) return sample;
        advanceSamplePos(e, v, inst, sampleLen, v.currentPlaybackRate);
        return sample;
    }

    /** The same fetch as one of the `n` sub-steps an oversampled FM rack takes
     *  per output frame (spec §5.5.1): the position moves a n-th of the
     *  playback rate, and what is counted in output samples — the crossfades
     *  of funk repeat and of the sample modifications — counts once a frame,
     *  on the `last` sub-step. */
    static double fetchTrackerSampleSub(Engine e, Voice v, Inst inst, int interpMode, double posOffset,
                                        int n, boolean last) {
        int binMax = SAMPLE_BIN_TOTAL - 1;
        if (inst.index == 0) return 0.0;

        int sampleLen = imax(v.activeSampleLength, 1);
        double keepPos = v.samplePos;
        if (posOffset != 0) v.samplePos = wrapReadPos(v, keepPos + posOffset, sampleLen);
        double sample = interpolateChannel(e, v, inst, interpMode, sampleLen, binMax, v.activeSamplePtr, LEFT);
        if (loopXfadeLive(v, inst)) {
            sample = loopXfadeMix(e, v, inst, interpMode, sampleLen, binMax, v.activeSamplePtr, LEFT, sample);
        }
        if (v.funkXfade > 0) {
            double w = (double) v.funkXfade / v.funkXfadeLen;
            sample = ghostChannel(e, v, inst, interpMode, sampleLen, binMax, v.activeSamplePtr,
                                  LEFT, v.funkXfadeOffset) * w + sample * (1.0 - w);
            if (last) v.funkXfade--;
        }
        if (v.modFunkXfade > 0) {
            double w = (double) v.modFunkXfade / v.modFunkXfadeLen;
            sample = ghostChannel(e, v, inst, interpMode, sampleLen, binMax, v.activeSamplePtr,
                                  LEFT, v.modFunkXfadeOffset) * w + sample * (1.0 - w);
            if (last) v.modFunkXfade--;
        }
        if (posOffset != 0) v.samplePos = keepPos;

        if (last && v.modXfade > 0) v.modXfade--;
        if (v.rampOutSamples > 0) return sample;
        advanceSamplePos(e, v, inst, sampleLen, v.currentPlaybackRate / n);
        return sample;
    }

    /** One sub-step of an FM operator (Fm), the common case written out: the
     *  Hermite over a plain sample, every tap inside it, no crossfade under
     *  way (a loop's included), no funk window, not ramping out. It is fetchTrackerSampleSub with
     *  the branches that case never takes left out — the same arithmetic in
     *  the same order, so the same bits — and anything else goes to that. */
    static double fetchOperatorSub(Engine e, Voice v, Inst inst, int interpMode, double posOffset,
                                   int n, boolean last) {
        if (interpMode == INTERP_DEFAULT && inst.index != 0 && v.rampOutSamples <= 0 &&
            v.funkXfade == 0 && v.modFunkXfade == 0 && v.modXfade == 0 &&
            v.funkPos < 0 && v.funkWindow < 0 && !SampleMod.isExtFunkOp(inst.modOpExt) && plainFetchOnly(v, inst) &&
            !loopXfadeLive(v, inst)) {
            int sampleLen = imax(v.activeSampleLength, 1);
            double pos = posOffset != 0 ? wrapReadPos(v, v.samplePos + posOffset, sampleLen) : v.samplePos;
            int i0 = iclamp((int) dclamp(pos, -2147483648.0, 2147483647.0), 0, sampleLen - 1);
            long base = v.activeSamplePtr + i0;
            if (i0 >= HERMITE_BEHIND && i0 + HERMITE_AHEAD <= sampleLen - 1 &&
                base + HERMITE_AHEAD <= SAMPLE_BIN_TOTAL - 1 && base + HERMITE_AHEAD < e.samplePoolLen) {
                byte[] bin = e.sampleBin;
                int b = (int) base;
                double[] pcm = e.pcmU8;
                double acc = hermite4(pcm[bin[b - 1] & 0xff], pcm[bin[b] & 0xff], pcm[bin[b + 1] & 0xff],
                                      pcm[bin[b + 2] & 0xff], pos - i0);
                advancePlain(e, v, sampleLen, v.currentPlaybackRate / n);
                return acc;
            }
        }
        return fetchTrackerSampleSub(e, v, inst, interpMode, posOffset, n, last);
    }

    /** How high an FM operator's sound reaches, in cycles per sample of its
     *  own: its loop's steepest step over 2π times its half-range. Negative
     *  when the operator is not a plainly read cycle and must stay at its
     *  rack's rate. Read at the trigger. */
    static double fmOperatorBand(Engine e, Voice v, Inst inst) {
        int mode = v.activeLoopMode & 3, ls = v.activeSampleLoopStart, le = v.activeSampleLoopEnd;
        long base = v.activeSamplePtr;
        if (inst.index == 0 || v.opl != null || v.psg != null || v.formant != null) return -1.0;
        if (!plainFetchOnly(v, inst) || v.funkPos >= 0 || v.funkWindow >= 0 || SampleMod.isExtFunkOp(inst.modOpExt)) return -1.0;
        if ((mode != 1 && mode != 2) || ls < 0 || le - ls < 2 || le - ls > FM_BAND_SCAN_MAX) return -1.0;
        if (le > v.activeSampleLength || v.samplePos < ls) return -1.0;
        /* A forward loop turns from its last byte to its first; a ping-pong
         * one turns back on itself, with no step across. */
        double prev = e.pcmU8[e.poolAt(base + (mode == 1 ? le - 1 : ls))];
        double lo = prev, hi = prev, step = 0.0;
        for (int i = ls; i < le; i++) {
            double x = e.pcmU8[e.poolAt(base + i)];
            double d = Math.abs(x - prev);
            if (d > step) step = d;
            if (x < lo) lo = x;
            if (x > hi) hi = x;
            prev = x;
        }
        if (!(hi > lo)) return 0.0;
        return step / (3.141592653589793 * (hi - lo));
    }

    static void startFastFade(Engine e, Voice v) {
        if (!v.active) return;
        Release.fire(e, v);
        v.noteFading = true;
        double ticks = dmax(FAST_FADE_SEC * e.bpm * 0.4, 1.0);
        v.activeFadeoutStep = (int) dmin(dmax(JsMath.round(1024.0 / ticks), 1), 0xfff);
    }

    /** How many samples a move from one rate to another takes (§8.8). The slope
     *  of the output follows the rate, so any glide at all leaves it without a
     *  corner; what a shorter one costs is the click, and the attack ramp's
     *  length keeps that some 55 dB down at the worst (a full-scale bass note
     *  leaping an octave where it is steepest; no glide at all is 20 dB louder). */
    private static int pitchGlideSamples(Engine e, double cur, double target, double spt, int kind) {
        int tick = spt >= 1 ? (int) JsMath.round(spt) : 1;
        if (kind == PITCH_GLIDE_SLIDE) return tick;     /* motion, whatever its size */
        if (!(cur > 0.0) || !(target > 0.0)) return 1;
        double up = target / cur;
        double down = cur / target;
        double interval = (up > down ? up : down) - 1.0;
        if (interval <= PITCH_GLIDE_FULL_RATIO) return tick;
        double len = (tick * PITCH_GLIDE_FULL_RATIO) / interval;
        if (kind == PITCH_GLIDE_NOTE) len = (len * PITCH_GLIDE_FULL_RATIO) / interval;
        int n = (int) JsMath.round(len);
        int fl = e.attackRampSamples < tick ? e.attackRampSamples : tick;
        return n < fl ? fl : n;
    }

    static void advancePitchRamp(Engine e, Voice v, double spt) {
        double target = v.playbackRate;
        if (v.snapPlaybackRate) {
            v.currentPlaybackRate = target;
            v.pitchRampSamples = 0;
            v.pitchRampStep = 0.0;
            v.snapPlaybackRate = false;
            return;
        }
        /* The target moved under a glide still running — a tick a sample shorter
         * than the glide, or anything that set the rate mid-tick: glide on from
         * HERE to the new target, never land on it from the old glide's last step. */
        if (v.pitchRampSamples > 0 && target != v.pitchRampTarget) v.pitchRampSamples = 0;
        if (v.pitchRampSamples > 0) {
            v.currentPlaybackRate += v.pitchRampStep;
            v.pitchRampSamples--;
            if (v.pitchRampSamples == 0) v.currentPlaybackRate = target;
        } else if (v.currentPlaybackRate != target) {
            int n = pitchGlideSamples(e, v.currentPlaybackRate, target, spt, v.pitchGlide);
            v.pitchRampTarget = target;
            if (n <= 1) {
                v.currentPlaybackRate = target;
                v.pitchRampSamples = 0;
                v.pitchRampStep = 0.0;
            } else {
                v.pitchRampStep = (target - v.currentPlaybackRate) / n;
                v.pitchRampSamples = n - 1;
                v.currentPlaybackRate += v.pitchRampStep;
            }
        }
    }

    static double advancePanRamp(Engine e, Voice v, double target, boolean wrap) {
        if (wrap && !v.snapPan) {
            double d = target - v.currentPan;
            if (d > 256) v.currentPan += 512;
            else if (d < -256) v.currentPan -= 512;
        }
        if (v.snapPan) {
            v.currentPan = target;
            v.panRampSamples = 0;
            v.panRampStep = 0.0;
            v.snapPan = false;
            return target;
        }
        if (v.panRampSamples > 0) {
            v.currentPan += v.panRampStep;
            v.panRampSamples--;
            if (v.panRampSamples == 0) v.currentPan = target;
        } else if (v.currentPan != target) {
            v.panRampStep = (target - v.currentPan) / e.volRampSamples;
            v.panRampSamples = e.volRampSamples - 1;
            v.currentPan += v.panRampStep;
        }
        if (wrap) {
            if (v.currentPan < 0) v.currentPan += 512;
            else if (v.currentPan >= 512) v.currentPan -= 512;
        }
        return v.currentPan;
    }

    static void advanceVolumeRamp(Engine e, Voice v, double div) {
        double target = (v.rowVolume / div) * (v.channelVolume / div);
        if (v.ctlOn) target *= v.ctlGain;
        if (v.snapMixVolume) {
            v.currentMixVolume = target;
            v.volRampSamples = 0;
            v.volRampStep = 0.0;
            v.snapMixVolume = false;
            return;
        }
        if (v.volRampSamples > 0) {
            v.currentMixVolume += v.volRampStep;
            v.volRampSamples--;
            if (v.volRampSamples == 0) v.currentMixVolume = target;
        } else if (v.currentMixVolume != target) {
            v.volRampStep = (target - v.currentMixVolume) / e.volRampSamples;
            v.volRampSamples = e.volRampSamples - 1;
            v.currentMixVolume += v.volRampStep;
        }
    }

    /** Per-sample fadeout glide (sampler.js advanceFadeout): walk fadeoutMix
     *  down the slope the tick set, never below the tick's own multiplier —
     *  where the glide ends, and what makes a reset to 1 land at once. */
    static double advanceFadeout(Voice v) {
        double m = v.fadeoutMix + v.fadeoutMixStep;
        v.fadeoutMix = m > v.fadeoutVolume ? m : v.fadeoutVolume;
        return v.fadeoutMix;
    }

    /** A level the host or the song sets outright, walked to its new value
     *  over the volume ramp (sampler.js ByteGlide); byte units, cur NaN = snap. */
    static final class ByteGlide {
        double cur = Double.NaN, aim, step;
        int left;

        /** One frame of the glide (ByteGlide.fill, a frame at a time). */
        double next(Engine e, int target) {
            if (Double.isNaN(cur)) { cur = target; aim = target; left = 0; }
            if (target != aim) {
                aim = target;
                step = (target - cur) / e.volRampSamples;
                left = e.volRampSamples;
            }
            if (left > 0) {
                left--;
                cur = left == 0 ? target : cur + step;
            }
            return cur;
        }
    }

    /** Per-sample glide of a voice's lane fader (sampler.js advanceFaderRamp). */
    static double advanceFaderRamp(Engine e, Voice v, int target) {
        if (Double.isNaN(v.faderCur)) {
            v.faderCur = target; v.faderAim = target; v.faderLeft = 0;
            return target;
        }
        if (target != v.faderAim) {
            v.faderAim = target;
            v.faderStep = (target - v.faderCur) / e.volRampSamples;
            v.faderLeft = e.volRampSamples;
        }
        if (v.faderLeft > 0) {
            v.faderLeft--;
            v.faderCur = v.faderLeft == 0 ? target : v.faderCur + v.faderStep;
        }
        return v.faderCur;
    }

    /** Per-sample glide of a voice's elevation (sampler.js advanceElevRamp). */
    static double advanceElevRamp(Engine e, Voice v, double target) {
        if (Double.isNaN(v.elevCur)) {
            v.elevCur = target; v.elevAim = target; v.elevLeft = 0;
            return target;
        }
        if (target != v.elevAim) {
            v.elevAim = target;
            v.elevStep = (target - v.elevCur) / e.volRampSamples;
            v.elevLeft = e.volRampSamples;
        }
        if (v.elevLeft > 0) {
            v.elevLeft--;
            v.elevCur = v.elevLeft == 0 ? target : v.elevCur + v.elevStep;
        }
        return v.elevCur;
    }
}
