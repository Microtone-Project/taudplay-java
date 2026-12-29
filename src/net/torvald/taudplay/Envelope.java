/*
 * Envelope walkers — port of envelope.js (taudplay-c envelope.c).
 *  - advancePfRole SKIPS zero-duration nodes, stopping at a sustain/loop
 *    boundary or maxIdx; seedPfRole settles the note-on seed past them.
 *  - the vol/pan walker FREEZES on zero-offset nodes (IT terminator).
 *
 * Copyright (C) 2026 CuriousTorvald. Licensed under the GNU Lesser General
 * Public License version 3 or later — see COPYING.LESSER.
 */
package net.torvald.taudplay;

import static net.torvald.taudplay.C.*;

final class Envelope {
    private Envelope() {}

    private static final int MAX_IDX = 24;

    /** A pitch/filter role's walk position (the C passes two pointers). */
    static final class PfBox {
        int idx;
        double time;
    }

    static boolean envPresent(int loopWord) { return ((loopWord >> 13) & 1) != 0; }
    static boolean envCarry(int loopWord) { return ((loopWord >> 6) & 1) != 0; }

    /* A 25-node envelope indexed by a node number. LOOP/SUSTAIN words can name
     * nodes up to 31; the JS throws on those (the array has 25 entries), so
     * any reading here is ours to choose — the last node — and every index a
     * file the JS can play produces reads exactly what it reads. */
    private static EnvPoint node(EnvPoint[] env, int i) { return env[i > MAX_IDX ? MAX_IDX : i]; }

    /* Resolve the active wrap region from LOOP and SUSTAIN words + key state:
     * start | end << 8, or -1 when no wrap. */
    private static int resolveEnvWrapStart(int loopWord, int sustainWord, boolean keyOff) {
        boolean susB = ((sustainWord >> 5) & 1) != 0;
        boolean loopB = ((loopWord >> 5) & 1) != 0;
        if (susB && !keyOff) return (sustainWord >> 8) & 0x1f;
        if (loopB) return (loopWord >> 8) & 0x1f;
        return -1;
    }
    private static int resolveEnvWrapEnd(int loopWord, int sustainWord, boolean keyOff) {
        boolean susB = ((sustainWord >> 5) & 1) != 0;
        boolean loopB = ((loopWord >> 5) & 1) != 0;
        if (susB && !keyOff) return sustainWord & 0x1f;
        if (loopB) return loopWord & 0x1f;
        return -1;
    }

    /** A node's volume out of the voice's full scale: 63, or 255 when the
     *  instrument's byte 14 bit 6 says its envelopes are 8-bit (§7.2).
     *  Divided by the integer, never multiplied by a reciprocal. */
    private static double volOf(Voice v, int value) {
        return dmin(dmax(value / (double) v.activeVolEnvMax, 0.0), 1.0);
    }

    private static void jumpToSustainEnd(Voice v) {
        int sus = v.activeVolEnvSustain;
        if (((sus >> 5) & 1) == 0) return;
        int susEnd = sus & 0x1f;
        if (v.envIndex >= susEnd) return;
        v.envIndex = susEnd;
        v.envTimeSec = 0.0;
        v.envVolume = volOf(v, node(v.activeVolEnv, susEnd).value);
    }

    static void applyKeyLift(Voice v, Inst inst) {
        if (!inst.nnaKeyLift()) return;
        jumpToSustainEnd(v);
    }

    static void forceKeyLift(Voice v) { jumpToSustainEnd(v); }

    /** A ONE-SHOT sample (loop mode 3) plays to its end whatever the key does
     *  (engine spec §8.2): a key-off — the pattern's, a delayed one, S $Dxny's
     *  key-off and release actions, a New Note Action's note-off, a layer
     *  parent's — passes it by, so neither its envelopes nor its fadeout
     *  release. A note cut, a note fade and a duplicate check still end it.
     *  Only a voice playing a sample of its own: a chip or formant voice, an
     *  FM rack and a layered parent take their key-offs as before. */
    static boolean playsThroughKeyOff(Engine e, Voice v) {
        return (v.activeLoopMode & 3) == 3 && v.opl == null && v.psg == null &&
               v.formant == null && v.fmRig == null && !v.fmOperator &&
               !e.instruments[v.instrumentId].isMeta();
    }

    /** A key-off reaching voice v: held while the lane's sustain pedal is down
     *  (Control), else keyOffNow. Returns whether it was released. */
    static boolean keyOff(Engine e, Voice v, boolean force) {
        if (Control.hold(e, v, force)) return false;
        return keyOffNow(e, v, force);
    }

    /** …past the pedal: released (and the sustain lifted as its instrument's
     *  NNA byte says, or always when `force`), unless it plays through. */
    static boolean keyOffNow(Engine e, Voice v, boolean force) {
        /* A key-off lets the note go — one that plays through it too (§9.22). */
        if (v.relArmed) Release.fire(e, v);
        if (playsThroughKeyOff(e, v)) return false;
        v.keyOff = true;
        if (force) forceKeyLift(v);
        else applyKeyLift(v, e.instruments[v.instrumentId]);
        return true;
    }

    /** Whether a wrap ending on node `end` turns the playhead round now: on the
     *  tick after it came to a node at the wrap's end OR PAST IT — a note let
     *  go behind its regular loop goes back into it — and only then, so one let
     *  go between two such nodes runs on to the next first (IT_MUSIC.ASM
     *  UpdateEnvelope). */
    private static boolean envTurns(int idx, int end, double timeSec, double tickSec) {
        return idx >= end && timeSec < tickSec;
    }

    /** Whether voice v fades out now. A note fade always does; a key-off does
     *  at once, unless the instrument's fade-out WAITS (byte 173 bit 5), which
     *  is Impulse Tracker's rule (IT_MUSIC.ASM UpdateVolumeEnvelope): then a
     *  volume envelope that runs, and has no regular loop to go round for ever,
     *  is played to its last node first, and there the note fades whether or
     *  not it was let go. Read from where the envelope stands, so one put back
     *  stops the fade. */
    static boolean fading(Voice v) {
        if (v.noteFading) return true;
        if (!v.fadeWaits || !v.hasVolEnv || !v.volEnvOn || ((v.activeVolEnvLoop >> 5) & 1) != 0) return v.keyOff;
        if (!v.keyOff && ((v.activeVolEnvSustain >> 5) & 1) != 0) return false;
        return v.envIndex >= MAX_IDX || offsetOf(v.activeVolEnv, v.envIndex) == 0.0;
    }

    /** How long node i lasts, seconds. */
    private static double offsetOf(EnvPoint[] env, int i) { return Tables.minifloatToDouble(node(env, i).offset); }

    /** Volume + pan envelope advance (once per tick). */
    static void advanceEnvelope(Engine e, Voice v, double tickSec) {
        EnvPoint[] volEnv = v.activeVolEnv;

        if (v.hasVolEnv && v.volEnvOn) {
            int wStart = resolveEnvWrapStart(v.activeVolEnvLoop, v.activeVolEnvSustain, v.keyOff);
            int wEnd = resolveEnvWrapEnd(v.activeVolEnvLoop, v.activeVolEnvSustain, v.keyOff);
            boolean wrapping = wStart >= 0;
            v.envVolWas = v.envVolume;

            if (wrapping && envTurns(v.envIndex, wEnd, v.envTimeSec, tickSec)) {
                if (v.envIndex != wStart) {     /* (a wrap onto itself holds) */
                    v.envTimeSec = 0.0;
                    v.envIndex = wStart;
                }
                v.envVolume = volOf(v, node(volEnv, v.envIndex).value);
            } else if (v.envIndex >= MAX_IDX) {
                int vEnd = node(volEnv, MAX_IDX).value;
                v.envVolume = volOf(v, vEnd);
                if (vEnd == 0 && !wrapping) Sampler.startRampOut(e, v);
            } else {
                double vOffset = Tables.minifloatToDouble(node(volEnv, v.envIndex).offset);
                int vCurValue = node(volEnv, v.envIndex).value;
                if (vOffset == 0.0) {
                    v.envVolume = volOf(v, vCurValue);
                    if (vCurValue == 0 && !wrapping) Sampler.startRampOut(e, v);
                } else {
                    v.envTimeSec += tickSec;
                    if (v.envTimeSec >= vOffset) {
                        v.envTimeSec -= vOffset;
                        v.envIndex = imin(v.envIndex + 1, MAX_IDX);
                        v.envVolume = volOf(v, node(volEnv, v.envIndex).value);
                    } else {
                        double cur = volOf(v, vCurValue);
                        double nxt = volOf(v, node(volEnv, imin(v.envIndex + 1, MAX_IDX)).value);
                        v.envVolume = cur + (nxt - cur) * (v.envTimeSec / vOffset);
                    }
                }
            }
        }

        if (!v.hasPanEnv || !v.panEnvOn) return;
        v.envPanWas = v.envPan;
        EnvPoint[] panEnv = v.activePanEnv;
        int pStart = resolveEnvWrapStart(v.activePanEnvLoop, v.activePanEnvSustain, v.keyOff);
        int pEnd = resolveEnvWrapEnd(v.activePanEnvLoop, v.activePanEnvSustain, v.keyOff);
        boolean pWrapping = pStart >= 0;

        if (pWrapping && envTurns(v.envPanIndex, pEnd, v.envPanTimeSec, tickSec)) {
            if (v.envPanIndex != pStart) {
                v.envPanTimeSec = 0.0;
                v.envPanIndex = pStart;
            }
            v.envPan = node(panEnv, v.envPanIndex).value / 255.0;
        } else if (v.envPanIndex >= MAX_IDX) {
            v.envPan = node(panEnv, MAX_IDX).value / 255.0;
        } else {
            double pOffset = Tables.minifloatToDouble(node(panEnv, v.envPanIndex).offset);
            if (pOffset == 0.0) {
                v.envPan = node(panEnv, v.envPanIndex).value / 255.0;
            } else {
                v.envPanTimeSec += tickSec;
                if (v.envPanTimeSec >= pOffset) {
                    v.envPanTimeSec -= pOffset;
                    v.envPanIndex = imin(v.envPanIndex + 1, MAX_IDX);
                    v.envPan = node(panEnv, v.envPanIndex).value / 255.0;
                } else {
                    double cur = node(panEnv, v.envPanIndex).value / 255.0;
                    double nxt = node(panEnv, imin(v.envPanIndex + 1, MAX_IDX)).value / 255.0;
                    v.envPan = cur + (nxt - cur) * (v.envPanTimeSec / pOffset);
                }
            }
        }
    }

    /** Generic 25-node walk shared by pitch and filter envelopes. */
    private static double advancePfRole(EnvPoint[] env, int loopWord, int susWord, boolean keyOff,
                                        double tickSec, PfBox box) {
        int susStart = resolveEnvWrapStart(loopWord, susWord, keyOff);
        int susEnd = resolveEnvWrapEnd(loopWord, susWord, keyOff);
        boolean susOn = susStart >= 0;
        int idx = box.idx;
        if (susOn && envTurns(idx, susEnd, box.time, tickSec)) {
            if (idx != susStart) { box.time = 0.0; idx = susStart; box.idx = idx; }
            return node(env, idx).value / 255.0;
        }
        if (idx >= MAX_IDX) return node(env, MAX_IDX).value / 255.0;
        while (idx < MAX_IDX && !(susOn && idx >= susEnd) && offsetOf(env, idx) == 0.0) idx++;
        if (susOn && idx >= susEnd && (idx != box.idx || offsetOf(env, idx) == 0.0)) {
            if (idx != susStart) { box.time = 0.0; idx = susStart; }
            box.idx = idx;
            return node(env, idx).value / 255.0;
        }
        box.idx = idx;
        if (idx >= MAX_IDX) return node(env, MAX_IDX).value / 255.0;
        double offset = Tables.minifloatToDouble(node(env, idx).offset);
        box.time += tickSec;
        if (box.time >= offset) {
            box.time -= offset;
            idx = imin(idx + 1, MAX_IDX);
            box.idx = idx;
            return node(env, idx).value / 255.0;
        }
        double cur = node(env, idx).value / 255.0;
        double nxt = node(env, imin(idx + 1, MAX_IDX)).value / 255.0;
        return cur + (nxt - cur) * (box.time / offset);
    }

    /** Seeds `box` at the note-on and returns the role's first value. */
    static double seedPfRole(EnvPoint[] env, int loopWord, int susWord, PfBox box) {
        box.idx = 0;
        box.time = 0.0;
        return advancePfRole(env, loopWord, susWord, false, 0.0, box);
    }

    static void advancePitchEnvelope(Engine e, Voice v, double tickSec) {
        if (!v.hasPitchEnv || !v.pitchEnvOn) return;
        v.envPitchWas = v.envPitchValue;
        PfBox box = e.pfBox;
        box.idx = v.envPitchIndex;
        box.time = v.envPitchTimeSec;
        v.envPitchValue = advancePfRole(v.activePitchEnv, v.activePitchEnvLoop,
            v.activePitchEnvSustain, v.keyOff, tickSec, box);
        v.envPitchIndex = box.idx;
        v.envPitchTimeSec = box.time;
    }

    static void advanceFilterEnvelope(Engine e, Voice v, double tickSec) {
        if (!v.hasFilterEnv || !v.filterEnvOn) return;
        v.envFilterWas = v.envFilterValue;
        PfBox box = e.pfBox;
        box.idx = v.envFilterIndex;
        box.time = v.envFilterTimeSec;
        v.envFilterValue = advancePfRole(v.activeFilterEnv, v.activeFilterEnvLoop,
            v.activeFilterEnvSustain, v.keyOff, tickSec, box);
        v.envFilterIndex = box.idx;
        v.envFilterTimeSec = box.time;
    }

    /** Where an envelope stands, in seconds from its first node (Z $DFxx). */
    static double elapsed(EnvPoint[] env, int idx, double timeSec) {
        for (int i = 0; i < idx && i < MAX_IDX; i++) timeSec += offsetOf(env, i);
        return timeSec;
    }

    /** A playhead put at such a time, straight through, whatever loops it has. */
    private static void seat(EnvPoint[] env, double sec, PfBox box) {
        int i = 0;
        while (i < MAX_IDX) {
            double span = offsetOf(env, i);
            if (span == 0.0) { sec = 0.0; break; }      /* the last node: it stays there */
            if (sec < span) break;
            sec -= span;
            i++;
        }
        box.idx = i;
        box.time = i < MAX_IDX ? sec : 0.0;
    }

    /** The level between node idx and the next, timeSec into it. */
    private static double between(EnvPoint[] env, int idx, double timeSec) {
        double span = offsetOf(env, idx), cur = node(env, idx).value;
        if (idx >= MAX_IDX || span == 0.0) return cur;
        return cur + (node(env, idx + 1).value - cur) * (timeSec / span);
    }

    /** A voice's envelopes — volume, pan, pitch, filter — each at its time,
     *  their values with them. */
    static void seek(Engine e, Voice v, double[] sec) {
        PfBox box = e.pfBox;
        seat(v.activeVolEnv, sec[0], box);
        v.envIndex = box.idx; v.envTimeSec = box.time;
        v.envVolume = dclamp(between(v.activeVolEnv, v.envIndex, v.envTimeSec) / (double) v.activeVolEnvMax, 0.0, 1.0);
        v.envVolMix = v.envVolume;
        v.envVolStep = 0.0;
        seat(v.activePanEnv, sec[1], box);
        v.envPanIndex = box.idx; v.envPanTimeSec = box.time;
        v.envPan = between(v.activePanEnv, v.envPanIndex, v.envPanTimeSec) / 255.0;
        if (v.hasPitchEnv) {
            seat(v.activePitchEnv, sec[2], box);
            v.envPitchIndex = box.idx; v.envPitchTimeSec = box.time;
            v.envPitchValue = between(v.activePitchEnv, v.envPitchIndex, v.envPitchTimeSec) / 255.0;
        }
        if (v.hasFilterEnv) {
            seat(v.activeFilterEnv, sec[3], box);
            v.envFilterIndex = box.idx; v.envFilterTimeSec = box.time;
            v.envFilterValue = between(v.activeFilterEnv, v.envFilterIndex, v.envFilterTimeSec) / 255.0;
        }
    }

    /** The node an envelope ends on when nothing holds it. The volume and pan
     *  walker freezes on the first node without a duration (§7.2); the pitch
     *  and filter walker skips those (§7.3), so its last comes after the last
     *  that has one. */
    private static int lastNode(EnvPoint[] env, boolean skips) {
        int i;
        if (skips) {
            for (i = MAX_IDX; i > 0; i--) if (offsetOf(env, i - 1) != 0.0) break;
        } else {
            for (i = 0; i < MAX_IDX; i++) if (offsetOf(env, i) == 0.0) break;
        }
        return i;
    }

    /** In place()'s node list: leave the envelope where it stands. */
    static final int LEAVE = 0xff;

    /** `/` (note effects "/ $vvpp"): the playheads put on nodes — volume, pan,
     *  pitch, filter — one past an envelope's end on its last. Only the
     *  envelopes the voice has are moved, and where of pitch and filter it has
     *  the one alone, that takes the pitch's node, or the filter's where the
     *  pitch's is LEAVE. The key, the fade and the wraps are as they were: from
     *  the node on the envelope runs by its own rules.
     *
     *  What an envelope gave on the tick before is the node's too, so S $77…$7E
     *  in the row's other slot stop it there, or let a stopped one go on from
     *  there. */
    static void place(Engine e, Voice v, int[] node) {
        int pitch = node[2], filter = node[3];
        if (!(v.hasPitchEnv && v.hasFilterEnv)) pitch = filter = pitch != LEAVE ? pitch : filter;
        if (v.hasVolEnv && node[0] != LEAVE) {
            double tick = e.rate * 2.5 / e.bpm;
            v.envIndex = imin(node[0], lastNode(v.activeVolEnv, false));
            v.envTimeSec = 0.0;
            v.envVolume = v.envVolWas = volOf(v, node(v.activeVolEnv, v.envIndex).value);
            /* A note that sounds glides to the node's level over the tick, as
             * it does between any two ticks' (§10.2); one struck on this row
             * begins there. */
            if (v.snapMixVolume) v.envVolMix = v.envVolume;
            v.envVolStep = tick > 0.0 ? (v.envVolume - v.envVolMix) / tick : 0.0;
        }
        if (v.hasPanEnv && node[1] != LEAVE) {
            v.envPanIndex = imin(node[1], lastNode(v.activePanEnv, false));
            v.envPanTimeSec = 0.0;
            v.envPan = v.envPanWas = node(v.activePanEnv, v.envPanIndex).value / 255.0;
        }
        if (v.hasPitchEnv && pitch != LEAVE) {
            v.envPitchIndex = imin(pitch, lastNode(v.activePitchEnv, true));
            v.envPitchTimeSec = 0.0;
            v.envPitchValue = v.envPitchWas = node(v.activePitchEnv, v.envPitchIndex).value / 255.0;
        }
        if (v.hasFilterEnv && filter != LEAVE) {
            v.envFilterIndex = imin(filter, lastNode(v.activeFilterEnv, true));
            v.envFilterTimeSec = 0.0;
            v.envFilterValue = v.envFilterWas = node(v.activeFilterEnv, v.envFilterIndex).value / 255.0;
        }
    }

    /** IT-style auto-vibrato: a 4096-TET pitch delta for this tick. */
    static int advanceAutoVibrato(Engine e, Voice v) {
        int depth0 = v.activeVibratoDepth;
        /* A controller's vibrato (Control) rides the instrument's own LFO, and
         * its depth past any sweep; an instrument with none turns at the
         * route's rate. */
        if (depth0 == 0 || v.activeVibratoSpeed == 0) {
            if (!v.ctlOn || v.ctlVibrato == 0.0) return 0;
            double steps = v.ctlVibratoHz * AUTOVIB_PHASE_STEPS * 2.5 / e.bpm;
            v.autoVibPhase = (v.autoVibPhase + (int) js_round(steps)) & (AUTOVIB_PHASE_STEPS - 1);
            int raw = Tables.lfoSample(e, v.autoVibPhase >> 2, v.activeVibratoWaveform, v.autoVibSmooth);
            return (int) js_round(raw * v.ctlVibrato / 127.0);
        }

        int ftSweep = v.activeVibratoSweep;
        int itRate = v.activeVibratoRate;
        /* The ramp and the phase move on, then are read, from the note's first
         * tick: Impulse Tracker's order (UpdateVibrato) and FastTracker 2's. */
        long t = ++v.autoVibTicksSinceTrigger;
        v.autoVibPhase = (v.autoVibPhase + v.activeVibratoSpeed) & (AUTOVIB_PHASE_STEPS - 1);
        int rampDepth;
        if (ftSweep != 0) {
            long q = ((long) depth0 * t) / ftSweep;
            rampDepth = q < depth0 ? (int) q : depth0;
        } else if (itRate != 0) {
            int q = ((int) (t * itRate)) >>> 8;
            rampDepth = q < depth0 ? q : depth0;
        } else {
            rampDepth = depth0;
        }
        /* The waveform is LFO_WAVE_*, + LFO_WAVE_HALF. */
        int rawSample = Tables.lfoSample(e, v.autoVibPhase >> 2, v.activeVibratoWaveform, v.autoVibSmooth);
        int pitchDelta = (rawSample * rampDepth * AUTOVIB_DEPTH_MUL) >> AUTOVIB_DEPTH_SHIFT;
        if (v.ctlOn && v.ctlVibrato != 0.0) pitchDelta += (int) js_round(rawSample * v.ctlVibrato / 127.0);
        return pitchDelta;
    }
}
