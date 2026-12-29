/*
 * Effect-column dispatch — port of effects.js (taudplay-c effects.c).
 *
 * Copyright (C) 2026 CuriousTorvald. Licensed under the GNU Lesser General
 * Public License version 3 or later — see COPYING.LESSER.
 */
package net.torvald.taudplay;

import static net.torvald.taudplay.C.*;

import java.util.function.Consumer;

final class Effects {
    private Effects() {}

    private static int resolveArg(int arg, int mem) { return arg != 0 ? arg : mem; }

    /** Every voice lane `vi` is sounding as ONE note: the foreground plus, for
     *  a metainstrument, its layer children. */
    private static void forEachLayerTarget(Engine e, Voice voice, int vi, Consumer<Voice> body) {
        body.accept(voice);
        for (int i = 0; i < e.bgCount; i++) {
            if (Spatial.isSoundingChild(e, e.bg[i], vi)) body.accept(e.bg[i]);
        }
    }

    /** A fine slide moved the note on the row's first tick, from `was` (§8.8,
     *  "A slide is motion, not an event"). The note moves at once; what SOUNDS
     *  hears the step across the row: the lag holds what is still to come,
     *  each of the row's ticks takes its share (Tick.fineSlideShare) and glides
     *  it over the tick, as a coarse slide's step is glided, so a row of fine
     *  slides is one line and not a staircase. A note struck on this row begins
     *  at its slid pitch. */
    private static void fineSlideLag(Voice voice, double was) {
        if (voice.snapPlaybackRate) voice.fineSlideLag = 0.0;
        else voice.fineSlideLag -= voice.noteVal - was;
    }

    /** A volume slide by 15 ($F0 up, $0F down; D, K and L) runs on the row's
     *  first tick as well: Impulse Tracker's rule and Scream Tracker 3's
     *  (IT_M_EFF.INC InitCommandD8, InitCommandD9). */
    private static void slideBy15(Engine e, Voice voice, int nibbles) {
        int step = nibbles == 0xf0 ? 0xf : nibbles == 0x0f ? -0xf : 0;
        if (step == 0) return;
        voice.noteVolume = iclamp(voice.noteVolume + step * e.volStep, 0, e.volMax);
        voice.rowVolume = voice.noteVolume;
    }

    /** Z $Dxyz — the plumbing commands: one plain thing each, done to the lane,
     *  that a converter needs and a song written in Taud does not. What is not
     *  defined here does nothing, for ever: a file may hold one of a later
     *  version's. */
    private static void plumbing(Engine e, Voice voice, int vi, int what, int arg) {
        switch (what) {
        case 0x0:
            /* $D000 — the glide stands still: its target and G's memory stay,
             * so the next G or L goes on with it. */
            if (arg == 0) voice.tonePortaSpeed = 0;
            break;
        /* $D100 — the row's instrument without a strike — and the setting $D11x
         * are read with the row's instrument (Row.takeSample, waitForLoop), and
         * $DFFF by the strike itself. */
        case 0xf: {
            /* $DFxx — the envelopes at tick $xx; $00 lets the note begin over,
             * held again and unfaded, a stopped envelope running again (as
             * InitPlayInstrument writes the flags afresh). A pattern delay's
             * repetition does not put them back. */
            double t = arg * 2.5 / e.bpm;
            double[] sec = { t, t, t, t };
            if (arg == 0xff || e.patternDelayActive) break;
            forEachLayerTarget(e, voice, vi, v -> {
                Envelope.seek(e, v, sec);
                if (arg == 0) {
                    v.volEnvOn = v.panEnvOn = v.pitchEnvOn = v.filterEnvOn = true;
                    v.keyOff = false;
                    v.noteFading = false;
                    v.fadeoutVolume = 1.0;
                    v.fadeoutMix = 1.0;
                    v.fadeoutMixStep = 0.0;
                }
            });
            break;
        }
        default: break;
        }
    }

    static void applyEffectRow(Engine e, Voice voice, int vi, int op, int rawArg, int ext, boolean hasExt) {
        switch (op) {
        case OP_NONE: break;
        case OP_COLON: break;
        case OP_SLASH: {
            /* A pattern delay's repetition leaves the envelopes to run on, but
             * where S $Dx strikes the note again it puts them back too
             * (Row.beginCell). */
            int[] node = { (rawArg >> 8) & 0xff, rawArg & 0xff,
                           hasExt ? (ext >> 8) & 0xff : Envelope.LEAVE, hasExt ? ext & 0xff : Envelope.LEAVE };
            if (e.patternDelayActive && voice.cellTick == 0) break;
            forEachLayerTarget(e, voice, vi, v -> Envelope.place(e, v, node));
            break;
        }
        case OP_7: break;
        case OP_1:
            e.updateGlobalBehaviour(rawArg >> 8);
            break;
        case OP_2: applySampleModEffect(e, voice, vi, rawArg, true, ext, hasExt); break;
        case OP_3: applySampleModEffect(e, voice, vi, rawArg, false, ext, hasExt); break;
        case OP_5: applyFilterParamEffect(e, voice, vi, rawArg, false); break;
        case OP_6: applyFilterParamEffect(e, voice, vi, rawArg, true); break;
        case OP_8: {
            int x = (rawArg >> 12) & 0xf;
            int y = (rawArg >> 8) & 0xf;
            int z = rawArg & 0xff;
            forEachLayerTarget(e, voice, vi, v -> {
                v.clipMode = x & 3;
                if (rawArg == 0) {
                    v.bitcrusherDepth = 0;
                    v.bitcrusherSkip = 0;
                    v.bitcrusherCounter = 0;
                    v.right.bitcrusherCounter = 0;
                } else if (y == 0 && z == 0) {
                    /* x000 — clip mode only */
                } else {
                    v.bitcrusherDepth = y;
                    v.bitcrusherSkip = z;
                    v.bitcrusherCounter = 0;
                    v.right.bitcrusherCounter = 0;
                }
            });
            break;
        }
        case OP_9: {
            int x = (rawArg >> 12) & 0xf;
            int z = rawArg & 0xff;
            forEachLayerTarget(e, voice, vi, v -> {
                v.clipMode = x & 3;
                if (rawArg == 0) v.overdriveAmp = 0;
                else if (z != 0) v.overdriveAmp = z;
            });
            break;
        }
        case OP_A: {
            int tr = (rawArg >> 8) & 0xff;
            if (tr != 0) e.tickRate = tr;
            break;
        }
        case OP_B:
            if (e.pendingOrderJump < 0) e.pendingOrderJump = iclamp(rawArg, 0, NUM_CUES - 1);
            break;
        case OP_C:
            if (e.pendingRowJump < 0) e.pendingRowJump = iclamp(rawArg, 0, 63);
            break;
        case OP_D: {
            int arg = resolveArg(rawArg, voice.mem.d);
            if (rawArg != 0) voice.mem.d = arg;
            int hi = (arg >> 8) & 0xff;
            int lo = hi & 0x0f;
            int hin = (hi >> 4) & 0x0f;
            if (hi == 0xff) {
                voice.noteVolume = imin(voice.noteVolume + 0xf * e.volStep, e.volMax); voice.rowVolume = voice.noteVolume;
            } else if (hin == 0xf && lo != 0) {
                voice.noteVolume = imax(voice.noteVolume - lo * e.volStep, 0); voice.rowVolume = voice.noteVolume;
            } else if (lo == 0xf && hin != 0) {
                voice.noteVolume = imin(voice.noteVolume + hin * e.volStep, e.volMax); voice.rowVolume = voice.noteVolume;
            } else if (hin == 0 && lo != 0) {
                voice.volSlide = -lo;
            } else if (lo == 0 && hin != 0) {
                voice.volSlide = hin;
            }
            slideBy15(e, voice, hi);
            break;
        }
        case OP_E:
        case OP_F: {
            int arg = resolveArg(rawArg, voice.mem.ef);
            boolean up = op == OP_F;
            if (rawArg != 0) voice.mem.ef = arg;
            if ((arg & 0xf000) == 0xf000) {
                int mag = arg & 0x0fff;
                int delta = up ? mag : -mag;
                double nv;
                if (e.toneMode == 1) nv = Tables.amigaSlideOnce(voice.noteVal, delta);
                else if (e.toneMode == 2) nv = Tables.linearFreqSlideOnce(voice.noteVal, delta);
                else nv = voice.noteVal + delta;
                double was = voice.noteVal;
                voice.noteVal = dclamp(nv, 0x20, 0xffff);
                voice.basePitch = voice.noteVal;
                voice.amigaPeriod = -1.0;
                voice.linearFreq = -1.0;
                fineSlideLag(voice, was);
            } else {
                voice.slideMode = up ? 2 : 1;
                voice.slideArg = up ? arg : -arg;
                voice.amigaPeriod = -1.0;
                voice.linearFreq = -1.0;
            }
            break;
        }
        case OP_G: {
            int arg = resolveArg(rawArg, voice.mem.g);
            if (rawArg != 0) voice.mem.g = arg;
            voice.tonePortaSpeed = arg;
            break;
        }
        case OP_H:
        case OP_U: {
            int sp = (rawArg >> 8) & 0xff;
            int dp = rawArg & 0xff;
            if (sp != 0) voice.mem.huSpeed = sp;
            if (dp != 0) voice.mem.huDepth = dp;
            voice.vibratoActive = true;
            voice.vibratoFineShift = op == OP_H ? 6 : 8;
            break;
        }
        case OP_I: {
            int arg = resolveArg(rawArg, voice.mem.i);
            if (rawArg != 0) voice.mem.i = arg;
            voice.tremorOn = 1;
            voice.tremorOnTime = ((arg >> 8) & 0xff) + 1;
            voice.tremorOffTime = (arg & 0xff) + 1;
            break;
        }
        case OP_J: {
            voice.arpActive = true;
            if (hasExt) {
                int off1 = resolveArg(rawArg, voice.mem.jExt1);
                int off2 = resolveArg(ext, voice.mem.jExt2);
                if (rawArg != 0) voice.mem.jExt1 = off1;
                if (ext != 0) voice.mem.jExt2 = off2;
                /* Signed: from $8000 on they go down. (The bytes below do not.) */
                voice.arpOff1 = off1 - ((off1 & 0x8000) << 1);
                voice.arpOff2 = off2 - ((off2 & 0x8000) << 1);
            } else {
                int arg = resolveArg(rawArg, voice.mem.j);
                if (rawArg != 0) voice.mem.j = arg;
                voice.arpOff1 = ((arg >> 8) & 0xff) << 8;
                voice.arpOff2 = (arg & 0xff) << 8;
            }
            break;
        }
        case OP_K: {
            int raw = (rawArg >> 8) & 0xff;
            int arg = raw != 0 ? (voice.mem.k = raw) : voice.mem.k;
            int hi = (arg >> 4) & 0xf, lo = arg & 0xf;
            voice.vibratoActive = true;
            voice.vibratoFineShift = 6;
            /* The nibbles are a tracker's 1-of-64 steps: × VOL_STEP, like D
             * and N (effects §3) — the volume column's slides are whole units
             * already. */
            if (lo != 0) voice.volColSlideDown = lo * e.volStep;
            else if (hi != 0) voice.volColSlideUp = hi * e.volStep;
            slideBy15(e, voice, arg);
            break;
        }
        case OP_L: {
            int raw = (rawArg >> 8) & 0xff;
            int arg = raw != 0 ? (voice.mem.l = raw) : voice.mem.l;
            int hi = (arg >> 4) & 0xf, lo = arg & 0xf;
            voice.tonePortaSpeed = voice.mem.g;
            if (lo != 0) voice.volColSlideDown = lo * e.volStep;
            else if (hi != 0) voice.volColSlideUp = hi * e.volStep;
            slideBy15(e, voice, arg);
            break;
        }
        case OP_M:
            voice.channelVolume = imin((rawArg >> 8) & 0xff, e.volMax);
            voice.channelVolumeSet = true;
            break;
        case OP_N: {
            voice.channelVolumeSet = true;
            int arg = resolveArg(rawArg, voice.mem.n);
            if (rawArg != 0) voice.mem.n = arg;
            int hi = (arg >> 8) & 0xff;
            int lo = hi & 0x0f;
            int hin = (hi >> 4) & 0x0f;
            if (hi == 0xff) voice.channelVolume = imin(voice.channelVolume + 0xf * e.volStep, e.volMax);
            else if (hin == 0xf && lo != 0) voice.channelVolume = imax(voice.channelVolume - lo * e.volStep, 0);
            else if (lo == 0xf && hin != 0) voice.channelVolume = imin(voice.channelVolume + hin * e.volStep, e.volMax);
            else if (hin == 0 && lo != 0) voice.nSlideDir = -lo;
            else if (lo == 0 && hin != 0) voice.nSlideDir = hin;
            break;
        }
        case OP_P: {
            voice.channelPanSet = true;
            int arg = resolveArg(rawArg, voice.mem.p);
            if (rawArg != 0) voice.mem.p = arg;
            int hi = (arg >> 8) & 0xff;
            int lo = hi & 0x0f;
            int hin = (hi >> 4) & 0x0f;
            if (hi == 0xff) Spatial.applyPanSlide(e, voice, -0xf);
            else if (hin == 0xf && lo != 0) Spatial.applyPanSlide(e, voice, lo);
            else if (lo == 0xf && hin != 0) Spatial.applyPanSlide(e, voice, -hin);
            else if (hin == 0 && lo != 0) voice.chanPanSlideRight = lo;
            else if (lo == 0 && hin != 0) voice.chanPanSlideLeft = hin;
            break;
        }
        case OP_O: {
            double off;
            if (hasExt) {
                double combined = (double) rawArg * 65536 + ext;
                off = combined != 0 ? combined : voice.mem.oExt;
                if (combined != 0) voice.mem.oExt = combined;
            } else {
                off = resolveArg(rawArg, voice.mem.o);
                if (rawArg != 0) voice.mem.o = (int) off;
            }
            if ((voice.activeLoopMode & 3) != 0 &&
                voice.activeSampleLoopEnd > voice.activeSampleLoopStart &&
                off > voice.activeSampleLoopEnd) {
                int loopLen = imax(voice.activeSampleLoopEnd - voice.activeSampleLoopStart, 1);
                off = voice.activeSampleLoopStart + fmod(off - voice.activeSampleLoopStart, loopLen);
            }
            voice.samplePos = off;
            break;
        }
        case OP_Q: {
            int arg = resolveArg(rawArg, voice.mem.q);
            int y = (arg >> 8) & 0xf;
            if (y != 0) {
                voice.mem.q = arg;
                voice.retrigInterval = y;
                voice.retrigVolMod = (arg >> 12) & 0xf;
                voice.retrigActive = true;
            }
            break;
        }
        case OP_R: {
            int sp = (rawArg >> 8) & 0xff;
            int dp = rawArg & 0xff;
            if (sp != 0) voice.mem.rSpeed = sp;
            if (dp != 0) voice.mem.rDepth = dp;
            voice.tremoloActive = true;
            break;
        }
        case OP_S: applySEffect(e, voice, vi, rawArg); break;
        case OP_T: {
            int hi = (rawArg >> 8) & 0xff;
            int lo = rawArg & 0xff;
            if (hi >= 0xfc && lo != 0) {
                /* T $FFxx..$FCxx (xx > 0): each prefix carries on where the
                 * one above stops — $FF 281..535, $FE 536..790, $FD 791..1045,
                 * $FC 1046.. */
                e.bpm = iclamp(0x118 + (0xff - hi) * 0xff + lo, BPM_MIN, BPM_MAX);
            } else if (hi == 0xfb && lo != 0) {
                /* T $FBxx (xx > 0): RESERVED, ignored. */
            } else if (hi != 0) {
                e.bpm = iclamp(hi + 0x19, BPM_MIN, BPM_MAX);
            } else {
                int low = rawArg & 0xff;
                switch (low & 0xf0) {
                case 0x00: voice.tempoSlideDir = -1; voice.tempoSlideAmount = low & 0x0f; voice.mem.tslide = low; break;
                case 0x10: voice.tempoSlideDir = 1; voice.tempoSlideAmount = low & 0x0f; voice.mem.tslide = low; break;
                default: break;
                }
            }
            break;
        }
        case OP_V:
            e.globalVolume = (rawArg >> 8) & 0xff;
            break;
        case OP_W: {
            int arg = resolveArg(rawArg, voice.mem.w);
            if (rawArg != 0) voice.mem.w = arg;
            int hi = (arg >> 8) & 0xff;
            int lo = hi & 0x0f;
            int hin = (hi >> 4) & 0x0f;
            if (hi == 0xff) e.globalVolume = imin(e.globalVolume + 0xf, 0xff);
            else if (hin == 0xf && lo != 0) e.globalVolume = imax(e.globalVolume - lo, 0);
            else if (lo == 0xf && hin != 0) e.globalVolume = imin(e.globalVolume + hin, 0xff);
            else if (hin == 0 && lo != 0) { voice.wSlideDir = -1; voice.wSlideAmount = lo; }
            else if (lo == 0 && hin != 0) { voice.wSlideDir = 1; voice.wSlideAmount = hin; }
            break;
        }
        case OP_Y: {
            int sp = (rawArg >> 8) & 0xff;
            int dp = rawArg & 0xff;
            if (sp != 0) voice.mem.ySpeed = sp;
            if (dp != 0) voice.mem.yDepth = dp;
            voice.panbrelloActive = true;
            break;
        }
        case OP_X: {
            if (e.tsSurroundModel == SURROUND_STEREO) break;
            double[] ang = new double[2];
            Spatial.anglesFromSpatialArg(rawArg, ang);
            Spatial.applyPanSet(e, voice, ang[0]);
            Spatial.applyElevation(e, voice, ang[1]);
            break;
        }
        case OP_4: {
            if (e.tsSurroundModel == SURROUND_STEREO) break;
            double[] ang = new double[2];
            Spatial.anglesFromSpatialArg(rawArg, ang);
            voice.spatialTargetAz = ang[0];
            voice.spatialTargetEl = e.tsSurroundModel == SURROUND_SPATIAL ? ang[1] : 0.0;
            break;
        }
        case OP_Z: {
            if ((rawArg & 0xf000) == 0xf000) {
                voice.funkMode = (rawArg >> 8) & 0xf;
                voice.funkSpeed = rawArg & 0xff;
                voice.funkOnRow = true;
                break;
            }
            if ((rawArg & 0xf000) == 0xe000) {
                /* Z $Exxx — the NOTE's fadeout step, $xxx in the record's
                 * units (bytes 172…173, a step of 1/1024 a tick), on every
                 * voice sounding it, layer children included, until its next
                 * trigger. An NNA ghost takes it along. */
                int step = rawArg & 0xfff;
                forEachLayerTarget(e, voice, vi, v -> v.activeFadeoutStep = step);
                break;
            }
            if ((rawArg & 0xf000) == 0xd000) {
                plumbing(e, voice, vi, (rawArg >> 8) & 0xf, rawArg & 0xff);
                break;
            }
            if (e.tsSurroundModel == SURROUND_STEREO) break;
            int raw = rawArg & 0xfff;
            int arg = resolveArg(raw, voice.mem.z);
            if (raw != 0) voice.mem.z = arg;
            if (arg != 0) { voice.spatialSlideActive = true; voice.channelPanSet = true; }
            break;
        }
        default:
            break;
        }
    }

    /** S $3x/$4x/$5x's nibble and low byte → LFO_WAVE_*: x bits 0…1 the shape,
     *  bit 3 the second set (ramp up, square up only, square down only, smooth
     *  random), bit 2 the phase (not here); the low byte's bit 7 starts the
     *  shape half a cycle on. Bit 6 is S $3x's own (vibratoWide). */
    private static int lfoWaveOf(int x, int lo) {
        int w = (x & 8) != 0 ? SECOND_WAVES[x & 3] : x & 3;
        return w | ((lo & 0x80) != 0 ? LFO_WAVE_HALF : 0);
    }
    private static final int[] SECOND_WAVES =
        { LFO_WAVE_RAMP_UP, LFO_WAVE_SQUARE_UP, LFO_WAVE_SQUARE_DOWN, LFO_WAVE_SMOOTH_RANDOM };

    /* S $77…$7E stop an envelope, or let it go on. The flag is on its MOTION:
     * the value it had stays in force (IT_MUSIC.ASM UpdateInstruments), and it
     * goes on from where it stopped. */

    private static void runVolEnv(Voice v, boolean run) {
        if (v.volEnvOn == run) return;
        double other = v.envVolWas;
        v.volEnvOn = run;
        v.envVolWas = v.envVolume;
        v.envVolume = other;
        v.envVolMix = v.envVolume;
        v.envVolStep = 0.0;
    }

    private static void runPanEnv(Voice v, boolean run) {
        if (v.panEnvOn == run) return;
        double other = v.envPanWas;
        v.panEnvOn = run;
        v.envPanWas = v.envPan;
        v.envPan = other;
    }

    private static void runPitchEnv(Voice v, boolean run) {
        if (v.pitchEnvOn == run) return;
        double other = v.envPitchWas;
        v.pitchEnvOn = run;
        v.envPitchWas = v.envPitchValue;
        v.envPitchValue = other;
    }

    private static void runFilterEnv(Voice v, boolean run) {
        if (v.filterEnvOn == run) return;
        double other = v.envFilterWas;
        v.filterEnvOn = run;
        v.envFilterWas = v.envFilterValue;
        v.envFilterValue = other;
    }

    private static void applySEffect(Engine e, Voice voice, int vi, int arg) {
        int sub = (arg >> 12) & 0xf;
        int x = (arg >> 8) & 0xf;
        switch (sub) {
        case 0x0:
            if (e.interpolationMode == INTERP_A500 || e.interpolationMode == INTERP_A1200) e.ledFilterOn = x == 0;
            break;
        case 0x1: voice.glissandoOn = x != 0; break;
        case 0x2: {
            voice.noteVal = dclamp(voice.noteVal + Tables.FINETUNE_OFFSET[x], 0x20, 0xffff);
            voice.basePitch = voice.noteVal;
            voice.amigaPeriod = -1.0;
            voice.linearFreq = -1.0;
            break;
        }
        case 0x3:
            voice.vibratoWave = lfoWaveOf(x, arg);
            voice.vibratoRetrig = (x & 4) == 0;
            voice.vibratoWide = (arg & 0x40) != 0;
            break;
        case 0x4: voice.tremoloWave = lfoWaveOf(x, arg); voice.tremoloRetrig = (x & 4) == 0; break;
        case 0x5: {
            /* Alone of the three it starts its oscillator over where it stands,
             * unless told to keep the phase: Impulse Tracker's S5x
             * (IT_M_EFF.INC InitCommandS5x). To random and from it there is no
             * phase to keep: that counts ticks (Tick). */
            boolean counted = (voice.panbrelloWave & 7) == LFO_WAVE_RANDOM;
            voice.panbrelloWave = lfoWaveOf(x, arg);
            voice.panbrelloRetrig = (x & 4) == 0;
            if (voice.panbrelloRetrig || counted != ((voice.panbrelloWave & 7) == LFO_WAVE_RANDOM)) {
                voice.panbrelloLfoPos = 0;
                voice.panbrelloSmooth.clear();
            }
            break;
        }
        case 0x6: e.finePatternDelayExtra += x; break;
        case 0x7: {
            boolean isMeta = voice.metaForeground;
            switch (x) {
            case 0x0: if (!isMeta) Trigger.applyPastNoteAction(e, vi, 0); break;
            case 0x1: if (!isMeta) Trigger.applyPastNoteAction(e, vi, 1); break;
            case 0x2: if (!isMeta) Trigger.applyPastNoteAction(e, vi, 2); break;
            case 0x3: voice.nnaOverride = 1; break;
            case 0x4: voice.nnaOverride = 2; break;
            case 0x5: voice.nnaOverride = 0; break;
            case 0x6: voice.nnaOverride = 3; break;
            case 0x7: case 0x8: forEachLayerTarget(e, voice, vi, v -> runVolEnv(v, x == 0x8)); break;
            case 0x9: case 0xa: forEachLayerTarget(e, voice, vi, v -> runPanEnv(v, x == 0xa)); break;
            case 0xb: case 0xc: forEachLayerTarget(e, voice, vi, v -> {
                if (v.hasPitchEnv) runPitchEnv(v, x == 0xc);
                else if (v.hasFilterEnv) runFilterEnv(v, x == 0xc);
            }); break;
            case 0xd: case 0xe: forEachLayerTarget(e, voice, vi, v -> runFilterEnv(v, x == 0xe)); break;
            default: break;
            }
            break;
        }
        case 0xa:
            /* S $Apsd — on an FM rack (§5.5.1), operator p's auto-vibrato:
             * speed s × 17, depth d × 17, for this note. The rack takes the
             * command whole, so a PSG operator inside it takes no register
             * write. */
            if (voice.fmRig != null) {
                Fm.setOperatorVibrato(voice.fmRig, x, (arg >> 4) & 0xf, arg & 0xf);
                break;
            }
            /* S $Afgr — on a voice sounding a formant instrument (item 212),
             * the vowel: openness f, frontness g, roundness r. The note's
             * whole tract hears it, layer children included.
             * S $Axxx — on a voice sounding a PSG instrument (§7.9), a
             * register write into that INSTRUMENT's run-time overlay. On any
             * other instrument it does nothing. */
            forEachLayerTarget(e, voice, vi, v -> {
                if (v.formant != null) Formant.setVowel(v.formant, x, (arg >> 4) & 0xf, arg & 0xf);
                else if (v.psg != null && v.psg.patch != null) Psg.writeRegister(v.psg.patch, arg & 0xfff);
            });
            break;
        case 0x9:
            /* S $9xxx — formant control (item 292), on every voice sounding a
             * formant instrument, layer children included. On any other
             * instrument it does nothing. */
            forEachLayerTarget(e, voice, vi, v -> {
                if (v.formant != null) Formant.command(e, v.formant, arg & 0xfff);
            });
            break;
        case 0x8:
            Spatial.applyPanSet(e, voice, arg & (e.tsSurroundModel == SURROUND_STEREO ? 0xff : 0x1ff));
            break;
        case 0xb:
            /* A row and its pattern delay's repetitions are ONE visit: the first
             * pass counts it and says where the song goes on, the others do
             * neither (as FT2; PT, ST3 and IT count at every one). */
            if (x == 0) voice.loopStartRow = e.rowIndex;
            else if (e.patternDelayActive) break;
            else if (voice.loopCount == 0) {
                voice.loopCount = x;
                e.pendingRowJump = voice.loopStartRow;
                e.pendingRowJumpLocal = true;
            } else {
                voice.loopCount--;
                if (voice.loopCount > 0) {
                    e.pendingRowJump = voice.loopStartRow;
                    e.pendingRowJumpLocal = true;
                }
            }
            break;
        case 0xc: if (x != 0) voice.cutAtTick = x; break;  /* a tick of the ROW, a late cell's too */
        case 0xd: break;
        case 0xe:
            if (e.sexWinningChannel < 0) {
                e.sexWinningChannel = vi;
                e.patternDelayRemaining = x;
            }
            break;
        case 0xf:
            voice.invertSpeed = arg & 0xff;
            voice.invertOnRow = true;       /* (the count runs on, as n_funkoffset does) */
            break;
        default:
            break;
        }
    }

    /** One instrument per layer target is stepped: `seen` holds the ids visited. */
    private static final class SeenSet {
        final int[] ids = new int[META_MAX_LAYERS + 1 + MAX_BG_VOICES * 2];
        int n;

        boolean add(int id) {
            for (int i = 0; i < n; i++) if (ids[i] == id) return true;
            if (n < ids.length) ids[n++] = id;
            return false;
        }
    }

    private static void sampleModClassic(Engine e, Voice v, int rawArg, boolean invert, SeenSet seen) {
        Inst inst = e.instruments[v.instrumentId];
        int op = (rawArg >> 4) & 0xf;
        boolean dup = seen.add(v.instrumentId);
        double[] region = new double[4];
        if (op == MOD_OFF) {
            if (!dup) inst.resetMod();
            v.modPeriod = 0;
            v.modTickCount = 0;
            v.modWritePos = 0;
            v.modExtended = false;
            return;
        }
        int code = SampleMod.decodeSampleRegion((rawArg >> 8) & 0xff, region);
        if (code == REGION_NONE) return;
        if (dup) { v.modPeriod = 0; return; }
        boolean moved = code == REGION_COMB
            ? inst.setModComb((int) region[2], region[3] != 0)
            : inst.setModRegion(region[0], region[1]);
        boolean swapped = inst.setModOp(op, invert);
        if (moved || swapped) {
            v.modTickCount = 0;
            v.modWritePos = 0;
        }
        v.modPeriod = SampleMod.modStepPeriod(rawArg & 0xf);
        v.modExtended = false;
    }

    private static void sampleModExt(Engine e, Voice v, int rawArg, boolean invert, int ext, SeenSet seen) {
        Inst inst = e.instruments[v.instrumentId];
        int f = (ext >> 12) & 0xf;
        int xuu = (((rawArg >> 4) & 0xf) << 8) | ((ext >> 4) & 0xff);
        int yk = ((rawArg & 0xf) << 4) | (ext & 0xf);
        boolean dup = seen.add(v.instrumentId);
        double[] region = new double[4];
        if (xuu == 0) {
            if (!dup) inst.resetMod();
            v.modPeriod = 0;
            v.modTickCount = 0;
            v.modWritePos = 0;
            v.modExtended = false;
            v.modStepTicks = 0;
            v.modSamplesIntoStep = 0;
            return;
        }
        int code = SampleMod.decodeSampleRegion((rawArg >> 8) & 0xff, region);
        if (code == REGION_NONE) return;
        if (dup) { v.modPeriod = 0; v.modExtended = false; return; }
        boolean moved = code == REGION_COMB
            ? inst.setModComb((int) region[2], region[3] != 0)
            : inst.setModRegion(region[0], region[1]);
        boolean swapped = inst.setModOpExt(xuu, invert, f);
        if (moved || swapped) {
            v.modTickCount = 0;
            v.modWritePos = 0;
            v.modSamplesIntoStep = 0;
        }
        v.modPeriod = 0;
        v.modExtended = true;
        v.modStepTicks = SampleMod.extYkPeriodTicks(yk);
    }

    private static void applySampleModEffect(Engine e, Voice voice, int vi, int rawArg, boolean invert, int ext, boolean hasExt) {
        SeenSet seen = new SeenSet();
        if (hasExt) {
            forEachLayerTarget(e, voice, vi, v -> sampleModExt(e, v, rawArg, invert, ext, seen));
        } else {
            forEachLayerTarget(e, voice, vi, v -> sampleModClassic(e, v, rawArg, invert, seen));
        }
    }

    private static void filterParamPush(Engine e, Voice v, SeenSet targets, boolean isResonance) {
        boolean found = false;
        for (int i = 0; i < targets.n; i++) if (targets.ids[i] == v.instrumentId) { found = true; break; }
        if (!found) return;
        Inst ti = e.instruments[v.instrumentId];
        Patch patch = Inst.patchAt(ti, v.activePatchIndex);
        boolean patchExtra = patch != null && patch.hasExtra;
        boolean overridden = ti.cutoffOverride >= 0 || ti.resonanceOverride >= 0;
        v.filterSfMode = patchExtra && !overridden ? patch.filterSfMode : ti.filterSfMode();
        if (isResonance) {
            v.activeDefaultResonance = ti.resonanceOverride < 0 && patchExtra
                ? patch.extraResonance : ti.defaultResonance16();
            v.currentResonance = v.activeDefaultResonance;
        } else {
            v.activeDefaultCutoff = ti.cutoffOverride < 0 && patchExtra
                ? patch.extraCutoff : ti.defaultCutoff16();
            v.currentCutoff = v.activeDefaultCutoff;
        }
        v.filterCutoffCached = -1;
        v.filterResonanceCached = -1;
    }

    /** notefx 5 (cutoff) / 6 (resonance) — instrument-wide filter parameters. */
    private static void applyFilterParamEffect(Engine e, Voice voice, int vi, int rawArg, boolean isResonance) {
        SeenSet targets = new SeenSet();
        targets.add(voice.instrumentId);
        for (int i = 0; i < e.bgCount; i++) {
            if (Spatial.isSoundingChild(e, e.bg[i], vi)) targets.add(e.bg[i].instrumentId);
        }
        for (int i = 0; i < targets.n; i++) {
            Inst ti = e.instruments[targets.ids[i]];
            int value;
            if (rawArg == 0xffff) value = -1;
            else if (ti.filterSfMode()) value = rawArg & 0xffff;
            else value = (rawArg >> 8) & 0xff;
            if (isResonance) ti.resonanceOverride = value;
            else ti.cutoffOverride = value;
        }
        for (int i = 0; i < MAX_VOICES; i++) if (e.voices[i].active) filterParamPush(e, e.voices[i], targets, isResonance);
        for (int i = 0; i < e.bgCount; i++) if (e.bg[i].active) filterParamPush(e, e.bg[i], targets, isResonance);
    }

    static int applyRetrigVolMod(int vol, int x, int step, int max) {
        int v;
        switch (x & 0xf) {
        case 0: case 8: v = vol; break;
        case 1: v = vol - 0x01 * step; break;
        case 2: v = vol - 0x02 * step; break;
        case 3: v = vol - 0x04 * step; break;
        case 4: v = vol - 0x08 * step; break;
        case 5: v = vol - 0x10 * step; break;
        case 6: v = (vol * 2) / 3; break;
        case 7: v = vol >> 1; break;
        case 9: v = vol + 0x01 * step; break;
        case 0xa: v = vol + 0x02 * step; break;
        case 0xb: v = vol + 0x04 * step; break;
        case 0xc: v = vol + 0x08 * step; break;
        case 0xd: v = vol + 0x10 * step; break;
        case 0xe: v = (vol * 3) / 2; break;
        case 0xf: v = vol << 1; break;
        default: v = vol; break;
        }
        return iclamp(v, 0, max);
    }
}
