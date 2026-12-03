/*
 * FM operator racks — Metainstrument type 4 — port of fm.js (taudplay-c fm.c).
 *
 * An operator may also be a low-meta instrument — an OPL channel or a PSG
 * pair — which is a generator rather than a waveform to read at an offset:
 * the modulation goes into the phase of what the channel outputs.
 *
 * A rig lives inside the voice that owns it (voice.rigStore): in the JS every
 * rig belongs to exactly one voice, is created by that voice's trigger (or by
 * a ghost's clone), and dies when the voice drops it.
 *
 * Copyright (C) 2026 CuriousTorvald. Licensed under the GNU Lesser General
 * Public License version 3 or later — see COPYING.LESSER.
 */
package net.torvald.taudplay;

import static net.torvald.taudplay.C.*;

final class Fm {
    private Fm() {}

    static void rigInit(FmRig rig, int count) { rig.init(count); }

    /** The rack's non-voice state onto a fresh rig: algorithm, gains, feedback taps. */
    static void rigClone(FmRig dst, FmRig src) {
        dst.init(src.count);
        dst.program = src.program;
        dst.programLen = src.programLen;
        for (int k = 0; k < src.count; k++) {
            dst.gain[k] = src.gain[k];
            dst.last[k] = src.last[k];
            dst.opGain[k] = src.opGain[k];
            dst.held[k] = src.held[k];
            dst.band[k] = src.band[k];
        }
        dst.summed = src.summed;
        dst.shared = src.shared;
        dst.allSummed = src.allSummed;
        dst.summedHeld = src.summedHeld;
        /* …and where the low-pass stands, so the copy carries on mid-wave. */
        System.arraycopy(src.dec, 0, dst.dec, 0, dst.dec.length);
    }

    static void referencedOperators(int[] program, int len, int count, boolean[] used) {
        java.util.Arrays.fill(used, 0, count, false);
        if (program == null) return;
        for (int i = 0; i < len; i++) {
            int w = program[i];
            if (w >= FM_WORD_OP) continue;
            int cls = w & ~FM_INDEX_MASK;
            if (cls != FM_WORD_OSC && cls != FM_WORD_MOD) continue;
            int k = w & FM_INDEX_MASK;
            if (k < count) used[k] = true;
        }
    }

    /** Random phase (byte 0 bit 2 of the rack, spec §5.5.1): the rack starts
     *  a random fraction of one period of the struck note into its sound — u
     *  drawn once a trigger, uniform in [0, 1), the period the note's at the
     *  song's tuning. A shift in TIME of the whole patch: every operator moves
     *  by its own playback rate times the same span. An operator moves only
     *  when it reads a loop from inside it, folded as that loop plays; a chip
     *  operator keeps the phase its chip keys on with. */
    static void randomPhase(Engine e, FmRig rig, double noteVal) {
        double span = (e.rate / (Tables.noteValToFreqHz(noteVal) * e.tuningRatio)) * e.random();
        for (int k = 0; k < rig.count; k++) {
            Voice v = rig.voices[k];
            if (v == null || !v.active || v.opl != null || v.psg != null) continue;
            int mode = v.activeLoopMode & 3;
            int ls = v.activeSampleLoopStart;
            int le = v.activeSampleLoopEnd;
            int len = le - ls;
            if ((mode != 1 && mode != 2) || len <= 0 || v.samplePos < ls || v.samplePos >= le) continue;
            double adv = span * Sampler.computePlaybackRate(e, v, v.noteVal, e.tuningRatio);
            if (!(adv > 0.0)) continue;
            if (mode == 1) {
                v.samplePos = ls + (v.samplePos - ls + adv) % len;
            } else {
                /* A ping-pong loop: out to its end and back is one lap. */
                double t = (v.samplePos - ls + adv) % (2.0 * len);
                if (t < len) {
                    v.samplePos = ls + t;
                } else {
                    v.samplePos = le - (t - len);
                    v.forward = false;
                }
            }
        }
    }

    static void seedGains(FmRig rig, Meta meta) {
        for (int k = 0; k < rig.count && k < meta.count; k++) {
            rig.gain[k] = Tables.META_MIX_GAIN[meta.layers[k].mixOctet & 0xff];
        }
    }

    private static double fmCycleFrames(Voice v) {
        int span = v.activeSampleLoopEnd - v.activeSampleLoopStart;
        if ((v.activeLoopMode & 3) != 0 && span > 0) return span;
        return imax(v.activeSampleLength, 1);
    }

    /* An OPL operator's value at output frame `frame`, read with `offset`
     * cycles of phase modulation (one cycle = 1024 of the chip's phase steps),
     * at unity volume. A channel that has rung out ends its operator. */
    private static double fmChipOperator(Engine e, Voice v, long frame, double offset) {
        OplState st = v.opl;
        st.pm = offset == 0 ? 0 : JsMath.round(offset * 1024);
        double s = Opl.render(e, st, frame, v.currentPlaybackRate, 1.0, v.keyOff);
        st.pm = 0;
        if (!Opl.channelAlive(st)) v.active = false;
        return s;
    }

    /* A PSG operator, read the same way: one cycle of the oscillator a cycle. */
    private static double fmPsgOperator(Engine e, Voice v, long frame, double offset) {
        PsgState st = v.psg;
        st.pm = offset == 0 ? 0 : JsMath.round((offset - Math.floor(offset)) * 4294967296.0) % 4294967296.0;
        double s = Psg.render(e, st, frame, v.currentPlaybackRate, v.keyOff);
        st.pm = 0;
        if (!Psg.channelAlive(st)) v.active = false;
        return s;
    }

    /* One operator's value at sub-step `sub` of the `n` its rack takes this
     * output frame (n = 1: the rack runs at the engine's rate, and this is
     * the whole of the frame). */
    private static double fmEvalOperator(Engine e, FmRig rig, int k, int interpMode, double spt, double offset,
                                         long frame, int sub, int n) {
        if (rig.done[k]) return rig.cur[k];
        rig.done[k] = true;
        Voice v = rig.voices[k];
        if (v == null || !v.active) { rig.cur[k] = 0.0; return 0.0; }
        Inst inst = e.instruments[v.instrumentId];
        double s;
        if (v.opl != null || v.psg != null) {
            /* A chip runs on its own clock, a sample of it an output frame:
             * read on the frame's first sub-step, with the modulation that
             * sub-step brings, and held for the rest. */
            if (sub == 0) {
                rig.held[k] = v.opl != null ? fmChipOperator(e, v, frame, offset) : fmPsgOperator(e, v, frame, offset);
            }
            s = rig.held[k];
        } else {
            double frames = offset == 0 ? 0 : offset * fmCycleFrames(v);
            s = n == 1 ? Sampler.fetchTrackerSample(e, v, inst, interpMode, frames)
                       : Sampler.fetchOperatorSub(e, v, inst, interpMode, frames, n, sub == n - 1);
        }
        double g = rig.gain[k];
        if (k != 0) {
            /* Its filter runs at the rack's rate (its coefficients are made
             * for it: voice.filterOversample); everything that shapes its
             * LEVEL moves once an output frame, on the first sub-step, and
             * holds. */
            s = Filter.applyVoiceFilterSelf(v, s);
            if (sub == 0) {
                Filter.advanceFilterGlide(e, v);
                v.envVolMix += v.envVolStep;
                double effEnvVol = v.hasVolEnv && v.volEnvOn ? v.envVolMix : 1.0;
                Sampler.advanceVolumeRamp(e, v, e.volDiv);
                g *= effEnvVol * Sampler.advanceFadeout(v) * v.activeAttenGain * (inst.instGlobalVolume / 255.0);
                if (v.rampOutSamples > 0) {
                    g *= v.rampOutGain;
                    v.rampOutGain -= v.rampOutStep;
                    v.rampOutSamples--;
                    if (v.rampOutSamples == 0) v.active = false;
                }
                if (v.attackRampSamples > 0) {
                    int elapsed = e.attackRampSamples - v.attackRampSamples;
                    g *= 0.5 - 0.5 * JsMath.cos((3.141592653589793 * elapsed) / e.attackRampSamples);
                    v.attackRampSamples--;
                }
                rig.opGain[k] = g;
            } else {
                g = rig.opGain[k];
            }
            /* The rate it reads at moves once a frame too, and AFTER the
             * frame's last sub-step: every sub-step of a frame steps by the
             * same rate, as operator 0's do (the mixer moves that one, after
             * the rack has run). */
            if (sub == n - 1) Sampler.advancePitchRamp(e, v, spt);
        }
        double out = s * g;
        rig.cur[k] = out;
        return out;
    }

    /* Summed operators (spec §5.5.1 "Summed operators"). What a value on the
     * algorithm's stack is made of: SUMMED operators that reach it only
     * through additions, negations and products with the shared principal
     * (`s`, a mask); a term of the shared principal alone (`h`); anything
     * else (`x`). */
    private static final class Term {
        int s;
        boolean h, x;
        void set(Term o) { s = o.s; h = o.h; x = o.x; }
    }

    /** The operators of a program that may be read at the engine's rate and
     *  added after the low-pass: the rack's value must split as F(fast,
     *  summed) = F(fast, 0) + F(0, summed) with the principal kept in both, so
     *  a summed operator modulates nothing, is modulated by nothing, has no
     *  feedback tap, and is multiplied only by the shared principal; and no
     *  term of the principal alone may reach the result. An operator that
     *  breaks a rule is taken out and the program read again. */
    static int summedCandidates(int[] program, int len, int count) {
        Term[] st = new Term[FM_STACK_MAX + 2];
        for (int i = 0; i < st.length; i++) st[i] = new Term();
        Term b = new Term(), a = new Term();
        boolean[] used = new boolean[FM_MAX_OPERATORS];
        int cand = 0, viol;
        boolean sharedPrincipal = principalIsDsp(program, len);
        if (program == null || count <= 0) return 0;
        if (count > FM_MAX_OPERATORS) count = FM_MAX_OPERATORS;
        referencedOperators(program, len, count, used);
        for (int k = 0; k < count; k++) if (used[k]) cand |= 1 << k;
        if (sharedPrincipal) cand &= ~1;
        while (cand != 0) {
            int sp = 0;
            viol = 0;
            for (int i = 0; i < len; i++) {
                int w = program[i];
                if (w >= FM_WORD_OP) {
                    switch (w) {
                    case FMOP_ADD:
                        if (sp >= 2) {
                            b.set(st[--sp]);
                            st[sp - 1].s |= b.s; st[sp - 1].h = st[sp - 1].h || b.h; st[sp - 1].x = st[sp - 1].x || b.x;
                        }
                        break;
                    case FMOP_MUL:
                        if (sp >= 2) {
                            b.set(st[--sp]);
                            a.set(st[sp - 1]);
                            if (a.s != 0 && (b.s != 0 || b.x)) viol |= a.s;
                            if (b.s != 0 && (a.s != 0 || a.x)) viol |= b.s;
                            Term r = st[sp - 1];
                            r.s = (b.h ? a.s : 0) | (a.h ? b.s : 0);
                            r.h = a.h && b.h;
                            r.x = a.x || b.x;
                        }
                        break;
                    case FMOP_DUP:
                        if (sp >= 1 && sp < FM_STACK_MAX) { st[sp].set(st[sp - 1]); sp++; }
                        break;
                    case FMOP_SWAP:
                        if (sp >= 2) { b.set(st[sp - 1]); st[sp - 1].set(st[sp - 2]); st[sp - 2].set(b); }
                        break;
                    default:   /* NEG keeps what a value is made of */
                        break;
                    }
                    continue;
                }
                int k = w & FM_INDEX_MASK;
                if (k >= count) continue;
                int cls = w & ~FM_INDEX_MASK;
                if (cls == FM_WORD_FB) {
                    viol |= cand & (1 << k);
                    if (sp < FM_STACK_MAX) { st[sp].s = 0; st[sp].h = false; st[sp].x = true; sp++; }
                    continue;
                }
                if (cls == FM_WORD_MOD && sp > 0) {
                    Term m = st[--sp];
                    viol |= m.s | (cand & (1 << k));
                }
                if (sp < FM_STACK_MAX) {
                    st[sp].s = (cand & (1 << k)) != 0 ? 1 << k : 0;
                    st[sp].h = sharedPrincipal && k == 0;
                    st[sp].x = st[sp].s == 0 && !st[sp].h;
                    sp++;
                }
            }
            if (sp > 0 && st[sp - 1].h) return 0;
            if ((viol & cand) == 0) break;
            cand &= ~viol;
        }
        return cand;
    }

    /** Choose this note's summed operators: the program's candidates whose
     *  sample is a cycle that stays clear of the engine's Nyquist frequency at
     *  the note's pitch (Sampler.fmOperatorBand). Their filters run at the
     *  engine's rate. Called by the trigger once the operators are struck. */
    static void chooseSummed(Engine e, FmRig rig) {
        rig.summed = 0;
        rig.shared = 0;
        rig.allSummed = false;
        if (e.fmOversample <= 1 || rig.program == null) return;
        int cand = summedCandidates(rig.program, rig.programLen, rig.count);
        if (cand == 0) return;
        if (principalIsDsp(rig.program, rig.programLen)) rig.shared = 1;
        for (int k = 0; k < rig.count; k++) {
            Voice v = rig.voices[k];
            if ((cand & (1 << k)) == 0 || v == null || !v.active) continue;
            double band = Sampler.fmOperatorBand(e, v, e.instruments[v.instrumentId]);
            if (!(band >= 0.0) || band * Sampler.computePlaybackRate(e, v, v.noteVal, e.tuningRatio) >= FM_SUMMED_LIMIT) continue;
            rig.band[k] = band;
            rig.summed |= 1 << k;
            if (k != 0) {
                v.filterOversample = 1;
                v.filterCutoffCached = -1;
                v.filterResonanceCached = -1;
            }
        }
        /* Nothing left at the rack's rate: the rack runs once a frame. */
        rig.allSummed = rig.summed != 0;
        for (int k = 0; k < rig.count; k++) {
            if (rig.voices[k] != null && ((rig.summed | rig.shared) & (1 << k)) == 0) rig.allSummed = false;
        }
    }

    /** Run the rack's algorithm once: one sub-step, or (`summedPass`) the
     *  summed operators alone at the engine's rate, every other operator and
     *  feedback tap reading 0 and the shared principal what its last sub-step
     *  read (or, when every operator is summed and there was no sub-step, its
     *  own read). */
    private static double runProgram(Engine e, FmRig rig, int interpMode, double spt, long frame, int sub, int n,
                                     int summed, boolean summedPass) {
        int[] prog = rig.program;
        double[] stack = rig.stack;
        int sp = 0;
        java.util.Arrays.fill(rig.done, false);

        for (int i = 0; i < rig.programLen; i++) {
            int w = prog[i];
            if (w >= FM_WORD_OP) {
                switch (w) {
                case FMOP_ADD:
                    if (sp >= 2) { double b = stack[--sp]; stack[sp - 1] += b; }
                    break;
                case FMOP_MUL:
                    if (sp >= 2) { double b = stack[--sp]; stack[sp - 1] *= b; }
                    break;
                case FMOP_NEG:
                    if (sp >= 1) stack[sp - 1] = -stack[sp - 1];
                    break;
                case FMOP_DUP:
                    if (sp >= 1 && sp < FM_STACK_MAX) { stack[sp] = stack[sp - 1]; sp++; }
                    break;
                case FMOP_SWAP:
                    if (sp >= 2) { double b = stack[sp - 1]; stack[sp - 1] = stack[sp - 2]; stack[sp - 2] = b; }
                    break;
                default:
                    break;
                }
                continue;
            }
            int k = w & FM_INDEX_MASK;
            if (k >= rig.count) continue;
            int cls = w & ~FM_INDEX_MASK;
            if (cls == FM_WORD_FB) {
                if (sp < FM_STACK_MAX) stack[sp++] = summedPass ? 0.0 : rig.last[k];
                continue;
            }
            double offset = cls == FM_WORD_MOD && sp > 0 ? stack[--sp] : 0.0;
            if (sp < FM_STACK_MAX) {
                double val;
                if ((summed & (1 << k)) == 0) {
                    val = !summedPass ? fmEvalOperator(e, rig, k, interpMode, spt, offset, frame, sub, n)
                        : (rig.shared & (1 << k)) == 0 ? 0.0
                        : rig.allSummed ? fmEvalOperator(e, rig, k, interpMode, spt, 0.0, frame, 0, 1)
                        : rig.cur[k];
                } else if (!summedPass) {
                    val = 0.0;
                } else {
                    /* Above 0.45 of the engine's rate it fades out by 0.5,
                     * where the rack's own low-pass would have taken it. A
                     * ghost's rack keeps the mask but not an operator that
                     * had already stopped (Trigger.ghostRig): that one reads 0. */
                    Voice ov = rig.voices[k];
                    double f = ov != null ? rig.band[k] * ov.currentPlaybackRate : 0.0;
                    val = fmEvalOperator(e, rig, k, interpMode, spt, 0.0, frame, 0, 1);
                    if (f > 0.45) val *= f >= 0.5 ? 0.0 : (0.5 - f) * 20.0;
                }
                stack[sp++] = val;
            }
        }

        if (!summedPass) for (int k = 0; k < rig.count; k++) if (rig.done[k]) rig.last[k] = rig.cur[k];
        return sp > 0 ? stack[sp - 1] : 0.0;
    }

    /** The rack's value for one output sample: its algorithm run at the
     *  rack's own rate — e.fmOversample times the engine's — through the
     *  low-pass that brings it down, read on the frame's last sub-step (spec
     *  §5.5.1, "The rack's own rate"). At a factor of 1 the algorithm's value
     *  IS the sample. */
    static double renderFmVoice(Engine e, Voice voice, int interpMode, double spt, long frame) {
        FmRig rig = voice.fmRig;
        int n = e.fmOversample;
        double y = 0.0;
        if (rig.program == null) return 0.0;
        if (n <= 1) return runProgram(e, rig, interpMode, spt, frame, 0, 1, 0, false);
        /* Summed operators are read once a frame and added after the
         * low-pass… only the default interpolation reads them (another runs
         * the whole rack at its own rate). */
        int summed = interpMode == INTERP_DEFAULT ? rig.summed : 0;
        if (summed == 0 || !rig.allSummed) {
            for (int s = 0; s < n; s++) {
                y = Tables.fmDecimate(e, rig.dec, runProgram(e, rig, interpMode, spt, frame, s, n, summed, false));
            }
        }
        if (summed != 0) {
            /* …a frame late: the low-pass delays what goes through it by a
             * frame, near enough, so the two halves keep their places against
             * each other. */
            y += rig.summedHeld;
            rig.summedHeld = runProgram(e, rig, interpMode, spt, frame, 0, 1, summed, true);
        }
        return y;
    }

    /** True when operator 0 is a DSP-ONLY principal (fmPrincipalIsDsp): the
     *  program ends by multiplying everything above it by operator 0 (`$0000
     *  $FF01`) and names it nowhere else (§5.5.1). */
    static boolean principalIsDsp(int[] program, int len) {
        if (program == null || len < 3 || program[len - 1] != FMOP_MUL || program[len - 2] != FM_WORD_OSC) return false;
        for (int i = 0; i < len - 2; i++) {
            int w = program[i];
            if (w < FM_WORD_OP && (w & FM_INDEX_MASK) == 0) return false;
        }
        return true;
    }

    /** S $Apsd on a rack (fmSetOperatorVibrato): operator p's auto-vibrato
     *  speed and depth, s × 17 and d × 17, for the note now sounding. */
    static void setOperatorVibrato(FmRig rig, int p, int s, int d) {
        int k = principalIsDsp(rig.program, rig.programLen) ? p + 1 : p;
        Voice v = k < rig.count ? rig.voices[k] : null;
        if (v == null) return;
        v.activeVibratoSpeed = s * 17;
        v.activeVibratoDepth = d * 17;
    }

    /** Detach and silence every operator the foreground voice of lane `vi` drives. */
    static void dropFmOperators(Engine e, int vi) {
        Voice fg = e.voices[vi];
        for (int i = e.bgCount - 1; i >= 0; i--) {
            Voice bg = e.bg[i];
            if (bg.fmOperator && bg.fmParent == fg) {
                bg.active = false;
                bg.fmOperator = false;
                bg.fmParent = null;
                bg.isLayerChild = false;
                e.bgRemoveAt(i);
            }
        }
    }
}
