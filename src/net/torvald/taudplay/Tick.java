/*
 * Per-tick voice processing (taudplay-c tick.c).
 *
 * A note-delay trigger (S $Dx) may swap the voice's instrument, so
 * nothing below caches one across it: every use indexes voice.instrumentId
 * afresh.
 *
 * Copyright (C) 2026 CuriousTorvald. Licensed under the GNU Lesser General
 * Public License version 3 or later — see COPYING.LESSER.
 */
package net.torvald.taudplay;

import static net.torvald.taudplay.C.*;

final class Tick {
    private Tick() {}

    private static final int FUNK_JITTER_DIVISOR = 16;
    private static final int EXT_FUNK_MODE = 3;

    private static int funkHop(int funkMode, int loopLen) { return imax(1, loopLen >> (funkMode & 3)); }

    private static int funkGridTop(int hop, int loopStart, int loopLen, int sampleLen) {
        return (int) floor((double) (sampleLen - loopLen - loopStart) / hop);
    }

    private static int funkGridIndex(int pos, int hop, int loopStart, int K) {
        if (pos < 0) return 0;
        return iclamp((int) js_round((double) (pos - loopStart) / hop), 0, K);
    }

    private static int uniformInt(Engine e, int n) {
        return imin((int) floor(e.random() * n), n - 1);
    }

    static int funkWalkStep(int funkMode, int walk, int loopStart, int loopLen, int sampleLen) {
        int hop = funkHop(funkMode, loopLen);
        int K = funkGridTop(hop, loopStart, loopLen, sampleLen);
        if (K <= 0) return loopStart;
        int n = funkGridIndex(walk, hop, loopStart, K);
        int next = (funkMode >> 2) == 1 ? (n - 1 < 0 ? K : n - 1) : (n + 1 > K ? 0 : n + 1);
        return loopStart + next * hop;
    }

    static int funkWalkPointer(Engine e, int funkMode, int walk, int loopStart, int loopLen, int sampleLen) {
        int family = funkMode >> 2;
        if (family < 2) return walk;
        int hop = funkHop(funkMode, loopLen);
        int K = funkGridTop(hop, loopStart, loopLen, sampleLen);
        if (K <= 0) return loopStart;
        if (family == 3) return loopStart + uniformInt(e, K + 1) * hop;
        int n = funkGridIndex(walk, hop, loopStart, K);
        int reach = imax(1, (int) js_round((double) (K + 1) / FUNK_JITTER_DIVISOR));
        int thrown = n + uniformInt(e, 2 * reach + 1) - reach;
        return loopStart + iclamp(thrown, 0, K) * hop;
    }

    private static void armModXfade(Engine e, int instId) {
        for (int i = 0; i < MAX_VOICES; i++) {
            Voice v = e.voices[i];
            if (v.active && v.instrumentId == instId) v.modXfade = MOD_XFADE_SAMPLES;
        }
        for (int i = 0; i < e.bgCount; i++) {
            Voice bg = e.bg[i];
            if (bg.active && bg.instrumentId == instId) bg.modXfade = MOD_XFADE_SAMPLES;
        }
    }

    /** One quarter tick of every sounding PSG pair's auto-advance — a lane's,
     *  a ghost's, an FM operator's (§5.5.4). Quarter 0 is the tick pass's;
     *  1…3 are the mixer's, at the frames a quarter of the tick apart. */
    static void psgQuarterPass(Engine e) {
        for (int i = 0; i < MAX_VOICES; i++) {
            Voice v = e.voices[i];
            if (v.psg != null && v.active) Psg.quarterTick(v.psg);
        }
        for (int i = 0; i < e.bgCount; i++) {
            Voice v = e.bg[i];
            if (v.psg != null && v.active) Psg.quarterTick(v.psg);
        }
    }

    /** Whether any voice is sounding a PSG pair: the mixer runs quarters only then. */
    static boolean psgLive(Engine e) {
        if (!e.hasPsg) return false;
        for (int i = 0; i < MAX_VOICES; i++) if (e.voices[i].psg != null && e.voices[i].active) return true;
        for (int i = 0; i < e.bgCount; i++) if (e.bg[i].psg != null && e.bg[i].active) return true;
        return false;
    }

    /** A voice out of sample sounds again, from silence if it had gone quiet, at
     *  the lane's level and pitch as a struck note does. */
    static void wakeVoice(Engine e, Voice v) {
        if (!v.ranOut) return;
        if (!v.active) {
            v.active = true;
            v.attackRampSamples = e.instruments[v.instrumentId].isChip() ? 0 : e.attackRampSamples;
            v.snapMixVolume = true;
            v.snapPlaybackRate = true;
            v.snapPan = true;
            /* …where its envelope and fade have got to meanwhile. */
            v.envVolMix = v.envVolume;
            v.envVolStep = 0.0;
            v.fadeoutMix = v.fadeoutVolume;
            v.fadeoutMixStep = 0.0;
        }
        v.ranOut = false;
        v.rampOutSamples = 0;
        v.rampOutGain = 0.0;
    }

    static void restartVoice(Engine e, Voice v) {
        if (v.takeInst != 0) Row.takeWaiting(e, v, -1.0);   /* Z $D111: a restart waits for no loop */
        wakeVoice(e, v);
        v.samplePos = v.activeSamplePlayStart;
        v.forward = true;
        /* The SAMPLE starts over, and nothing else of the note: its envelopes,
         * its key-off, its fade and its auto-vibrato go on (Impulse Tracker's
         * CommandQ writes the sample's position alone, IT_M_EFF.INC :2560;
         * FastTracker 2's doMultiNoteRetrig calls triggerNote, never
         * triggerInstrument). A voice whose sound Trigger.retrigHandOff gave to
         * a ghost is a fresh note. */
        if (v.retrigFresh) {
            v.keyOff = false;
            v.envIndex = 0; v.envTimeSec = 0.0;
            v.envPanIndex = 0; v.envPanTimeSec = 0.0;
            v.envPan = v.activePanEnv[0].value / 255.0;
            Envelope.PfBox box = e.pfBox;
            if (v.hasPitchEnv) {
                v.envPitchValue = Envelope.seedPfRole(v.activePitchEnv, v.activePitchEnvLoop, v.activePitchEnvSustain, box);
                v.envPitchIndex = box.idx;
                v.envPitchTimeSec = box.time;
            } else {
                v.envPitchValue = PITCH_ENV_REST; v.envPitchIndex = 0; v.envPitchTimeSec = 0.0;
            }
            if (v.hasFilterEnv) {
                v.envFilterValue = Envelope.seedPfRole(v.activeFilterEnv, v.activeFilterEnvLoop, v.activeFilterEnvSustain, box);
                v.envFilterIndex = box.idx;
                v.envFilterTimeSec = box.time;
            } else {
                v.envFilterValue = 0.5; v.envFilterIndex = 0; v.envFilterTimeSec = 0.0;
            }
            v.fadeoutVolume = 1.0;
            v.fadeoutMix = 1.0;
            v.fadeoutMixStep = 0.0;
            v.autoVibPhase = 0;
            v.autoVibTicksSinceTrigger = 0;
            v.autoVibSmooth.clear();
        }
        Loops.start(v);
        v.filterY1 = 0.0; v.filterY2 = 0.0; v.filterX1 = 0.0; v.filterX2 = 0.0;
        v.right.filterY1 = 0.0; v.right.filterY2 = 0.0;
        v.right.filterX1 = 0.0; v.right.filterX2 = 0.0;
        if (v.harm != null) v.harm.epoch = 0;
        if (v.harmOuter != null) v.harmOuter.epoch = 0;
        v.right.bitcrusherCounter = 0;
        v.right.bitcrusherHeld = 0.0;
        v.right.nesDpcmCounter = 63;
        /* An OPL channel restarts the way the chip re-keys one: the attack
         * from wherever each envelope stands, the phase from zero (§5.5.2).
         * Unless retrigHandOff gave its sound to a ghost, which took those
         * envelopes along: then it keys on from silence, as for a fresh note. */
        boolean carry = !v.retrigFresh;
        v.retrigFresh = false;
        if (v.opl != null && v.opl.patch != null) Opl.keyOn(v.opl, v.opl.patch, carry);
        /* …and a PSG pair the same way; an oscillator with its X flag set
         * restarts its internal status here too, as at any key-on (§5.5.4). */
        if (v.psg != null && v.psg.patch != null) Psg.keyOn(v.psg, v.psg.patch, carry);
        /* A voice sounding a formant instrument says its syllable again (item 212). */
        if (v.formant != null) Formant.restart(e, v.formant);
    }

    private static void advanceSampleMod(Engine e, Voice voice) {
        if (voice.modPeriod == 0 || !voice.active || voice.modExtended) return;
        Inst inst = e.instruments[voice.instrumentId];
        if (inst.modOp == MOD_OFF) return;
        int sampleLen = imax(voice.activeSampleLength, 1);
        ModGeom g = SampleMod.resolveModGeom(voice.modGeom, inst, voice.activeSampleLoopStart, voice.activeSampleLoopEnd, sampleLen);
        if (!g.live) return;
        if (++voice.modTickCount < voice.modPeriod) return;
        voice.modTickCount = 0;
        int step = SampleMod.MOD_STEP[inst.modOp];
        if (inst.modOp == MOD_INVERT) {
            for (int n = 0; n < MOD_WALK_SCAN; n++) {
                voice.modWritePos = (voice.modWritePos + 1) % imax(g.dl, 1);
                int i = g.ds + voice.modWritePos;
                if (SampleMod.modTouches(g, inst.modInvert, i)) { inst.toggleModBit(i, sampleLen); break; }
            }
            return;
        }
        inst.snapshotModState();
        if (SampleMod.isRolOp(inst.modOp)) {
            inst.modRot = (inst.modRot + step) % g.dl;
            inst.modOn = inst.modRot != 0;
        } else if (SampleMod.isJumpOp(inst.modOp)) {
            inst.modRot = SampleMod.jumpRot(e, inst.modOp, g.dl);
            inst.modOn = inst.modRot != 0;
        } else if (SampleMod.isRndOp(inst.modOp)) {
            inst.modScatter = SampleMod.scatterReach(inst.modOp, g.dl);
            inst.modSeed = SampleMod.scatterSeed(e);
            inst.modOn = inst.modScatter > 0;
        } else {
            inst.modSub = (inst.modSub + step) & 0xff;
            inst.modOn = inst.modSub != 0;
        }
        armModXfade(e, voice.instrumentId);
    }

    private static void stepExtendedModOnce(Engine e, Voice voice, Inst inst, ModGeom g, int sampleLen) {
        inst.modStepIndex++;
        SampleMod.ExtOp op = SampleMod.decodeExtOp(inst.modOpExt);
        int dl = imax(g.dl, 1);
        switch (op.kind) {
        case EXT_KIND_NOOP:
            break;
        case EXT_KIND_INVERT: {
            for (int n = 0; n < MOD_WALK_SCAN; n++) {
                voice.modWritePos = (voice.modWritePos + 1) % dl;
                int i = g.ds + voice.modWritePos;
                if (SampleMod.extModTouches(g, inst.modInvert, inst.modF, inst.modStepIndex, i)) {
                    inst.toggleModBit(i, sampleLen);
                    break;
                }
            }
            break;
        }
        case EXT_KIND_INVERT_JIT: {
            int reach = imax(1, (int) js_round(SampleMod.extJitterFrac((int) op.param) * dl));
            for (int n = 0; n < MOD_WALK_SCAN; n++) {
                int jitter = (int) floor(e.random() * (2 * reach + 1)) - reach;
                voice.modWritePos = (((voice.modWritePos + 1 + jitter) % dl) + dl) % dl;
                int i = g.ds + voice.modWritePos;
                if (SampleMod.extModTouches(g, inst.modInvert, inst.modF, inst.modStepIndex, i)) {
                    inst.toggleModBit(i, sampleLen);
                    break;
                }
            }
            break;
        }
        case EXT_KIND_FUNK:
        case EXT_KIND_FUNK_JIT: {
            inst.modFunkLen = dl;
            inst.modFunkWalk = funkWalkStep(EXT_FUNK_MODE, inst.modFunkWalk, g.ds, dl, sampleLen);
            int pos = inst.modFunkWalk;
            if (op.kind == EXT_KIND_FUNK_JIT) {
                int hop = funkHop(EXT_FUNK_MODE, dl);
                int K = funkGridTop(hop, g.ds, dl, sampleLen);
                if (K > 0) {
                    int reach = imax(1, (int) js_round(SampleMod.extJitterFrac((int) op.param) * (K + 1)));
                    int n = funkGridIndex(inst.modFunkWalk, hop, g.ds, K);
                    int thrown = n + uniformInt(e, 2 * reach + 1) - reach;
                    pos = g.ds + iclamp(thrown, 0, K) * hop;
                }
            }
            inst.modFunkPos = pos;
            break;
        }
        case EXT_KIND_MIRROR:
            inst.modExtMirror = !inst.modExtMirror;
            inst.modOn = inst.modExtMirror;
            break;
        case EXT_KIND_SWAP:
            if (dl >= 2) {
                int a = g.ds + (int) floor(e.random() * dl);
                int b2 = g.ds + (int) floor(e.random() * dl);
                if (b2 == a) b2 = g.ds + ((a - g.ds + 1) % dl);
                inst.modExtSwapA = a;
                inst.modExtSwapB = b2;
                inst.modOn = true;
            }
            break;
        case EXT_KIND_ROL:
            inst.snapshotModState();
            inst.modRot = ((inst.modRot + (int) op.param) % dl + dl) % dl;
            inst.modOn = inst.modRot != 0;
            armModXfade(e, voice.instrumentId);
            break;
        case EXT_KIND_JUMP_N: {
            int param = (int) op.param;
            int slice = imax(1, (int) js_round((double) dl / param));
            int idx = imin((int) floor(e.random() * param), param - 1);
            inst.snapshotModState();
            inst.modRot = (idx * slice) % dl;
            inst.modOn = true;
            armModXfade(e, voice.instrumentId);
            break;
        }
        case EXT_KIND_JUMP_N_BOUNDED: {
            inst.snapshotModState();
            int reach = imax(1, (int) js_round((double) dl / op.param));
            int thrown = (int) floor(e.random() * (2 * reach + 1)) - reach;
            inst.modRot = ((thrown % dl) + dl) % dl;
            inst.modOn = true;
            armModXfade(e, voice.instrumentId);
            break;
        }
        case EXT_KIND_SCATTER:
            inst.snapshotModState();
            inst.modScatter = imax(1, imin((int) js_round(dl * op.param), dl));
            inst.modSeed = SampleMod.scatterSeed(e);
            inst.modOn = inst.modScatter > 0;
            armModXfade(e, voice.instrumentId);
            break;
        case EXT_KIND_SUB:
            inst.snapshotModState();
            inst.modSub = (inst.modSub + (int) op.param) & 0xff;
            inst.modOn = inst.modSub != 0;
            armModXfade(e, voice.instrumentId);
            break;
        case EXT_KIND_XOR:
            inst.snapshotModState();
            inst.modXor = (inst.modXor ^ (int) op.param) & 0xff;
            inst.modOn = inst.modXor != 0;
            armModXfade(e, voice.instrumentId);
            break;
        case EXT_KIND_BITROT:
            inst.modBitRot = (((inst.modBitRot + (int) op.param) % 8) + 8) % 8;
            inst.modOn = inst.modBitRot != 0;
            break;
        case EXT_KIND_BITPERM:
            inst.modBitPermIdx = (int) op.param;
            inst.modBitPermOn = !inst.modBitPermOn;
            inst.modOn = inst.modBitPermOn;
            break;
        default:
            break;
        }
    }

    /** Argument-extension clock: stepped per SAMPLE from the mixer. */
    static void advanceSampleModExtended(Engine e, Voice voice, double spt) {
        if (!voice.modExtended || !voice.active) return;
        Inst inst = e.instruments[voice.instrumentId];
        if (inst.modOpExt == 0 || voice.modStepTicks <= 0) return;
        int sampleLen = imax(voice.activeSampleLength, 1);
        ModGeom g = SampleMod.resolveModGeom(voice.modGeom, inst, voice.activeSampleLoopStart, voice.activeSampleLoopEnd, sampleLen);
        if (!g.live) return;
        voice.modSamplesIntoStep += 1.0;
        double periodSamples = voice.modStepTicks * spt;
        if (periodSamples <= 0 || voice.modSamplesIntoStep < periodSamples) return;
        voice.modSamplesIntoStep -= periodSamples;
        stepExtendedModOnce(e, voice, inst, g, sampleLen);
    }

    private static void fireNoteAction(Engine e, Voice voice, int vi) {
        switch (voice.delayedAction) {
        case 0:
            Envelope.keyOff(e, voice, false);
            break;
        case 1:
            Release.fire(e, voice);
            Sampler.startCutRamp(e, voice);
            Trigger.cutLayerChildren(e, vi);
            break;
        case 2:
            break;
        case 3:
            Release.fire(e, voice);
            voice.noteFading = true;
            break;
        case 4:
            Envelope.keyOff(e, voice, true);
            for (int i = 0; i < e.bgCount; i++) {
                Voice bg = e.bg[i];
                if (Spatial.isSoundingChild(e, bg, vi)) Envelope.keyOff(e, bg, true);
            }
            break;
        default:
            break;
        }
    }

    private static void updateFilterCutoff(Voice v) {
        if (v.hasFilterEnv) {
            if (v.filterSfMode) {
                int baseCut = v.activeDefaultCutoff < 0xffff ? v.activeDefaultCutoff : 13500;
                v.currentCutoff = (int) dclamp(trunc(baseCut * v.envFilterValue), 0, 0xffff);
            } else {
                int baseCut = v.activeDefaultCutoff < 255 ? v.activeDefaultCutoff : 254;
                v.currentCutoff = (int) dclamp(trunc(baseCut * v.envFilterValue), 0, 254);
            }
        }
    }

    /** What the pitch envelope adds to the note: node $80 nothing, and a step an
     *  eighth of a semitone (TAUD_ENGINE_SPEC.md §7.4). */
    private static int pitchEnvDelta(Voice v) {
        return v.hasPitchEnv
            ? (int) js_round(((v.envPitchValue - PITCH_ENV_REST) * 255.0 * 4096.0) / 96.0)
            : 0;
    }

    /** What a row scheduled for a later tick of itself: the note cut (S $Cx),
     *  the delayed cell (S $Dx) and the S $Dxny follow-up action. They fire at
     *  the boundary that STARTS their tick, as a row's own events fire at the
     *  boundary that starts the row (TAUD_ENGINE_SPEC.md §2.2, §6.3), and
     *  before that tick's effects (applyTickEffects), whenever the row goes on. */
    static void applyTickEvents(Engine e) {
        for (int vi = 0; vi < MAX_VOICES; vi++) {
            Voice voice = e.voices[vi];
            if (voice.cutAtTick != e.tickInRow && voice.noteDelayTick != e.tickInRow &&
                voice.keyOffTick != e.tickInRow && voice.noteActionTick != e.tickInRow) continue;

            if (voice.cutAtTick == e.tickInRow) {
                Release.fire(e, voice);
                voice.noteVolume = 0;
                voice.rowVolume = 0;
                voice.noteWasCut = true;
            }

            if (voice.noteDelayTick == e.tickInRow) Row.beginDelayedCell(e, vi);
            if (voice.keyOffTick == e.tickInRow) {
                voice.keyOffTick = -1;
                Envelope.keyOff(e, voice, false);
            }

            if (voice.noteActionTick == e.tickInRow) {
                fireNoteAction(e, voice, vi);
                voice.noteActionTick = -1;
            }
        }
    }

    /* pitchMotionTick's answer: the note moved, and it is a portamento
     * changing the note, not bending it (§8.8). */
    private static final int SLID = 1, PORTA_JUMP = 2;

    /** A step of the voice's pitch slide (E, F coarse) and tone portamento (G,
     *  L), on a tick they run: its note moves. The lane's own voices and the
     *  release voices following a lane (Release) alike. Returns SLID and
     *  PORTA_JUMP. */
    private static int pitchMotionTick(Engine e, Voice voice) {
        /* Pitch slides (E/F coarse). */
        boolean slid = false, portaJump = false;
        if (voice.slideMode == 1 || voice.slideMode == 2) {
            double nv;
            slid = true;
            if (e.toneMode == 1) nv = Tables.amigaSlideTick(voice, voice.slideArg);
            else if (e.toneMode == 2) nv = Tables.linearFreqSlideTick(voice, voice.slideArg);
            else nv = voice.noteVal + voice.slideArg;
            voice.noteVal = dclamp(nv, 0x20, 0xffff);
            voice.basePitch = voice.noteVal;
        }

        /* Tone portamento (G). */
        if (voice.tonePortaTarget >= 0 && voice.tonePortaSpeed > 0) {       /* (Z $D000 pauses it) */
            double target = voice.tonePortaTarget;
            int sp = voice.tonePortaSpeed;
            boolean underway = voice.portaUnderway, arrived;
            double left;                                /* still to go after this step, in sp's unit */
            if (e.toneMode == 2) {
                if (voice.linearFreq < 0.0) voice.linearFreq = Tables.noteValToFreqHz(voice.noteVal);
                double targetFreq = Tables.noteValToFreqHz(target);
                double dir = targetFreq > voice.linearFreq ? 1.0 : -1.0;
                voice.linearFreq += dir * sp;
                left = (targetFreq - voice.linearFreq) * dir;
                if ((dir > 0 && voice.linearFreq >= targetFreq) || (dir < 0 && voice.linearFreq <= targetFreq)) {
                    voice.linearFreq = targetFreq;
                    voice.noteVal = target;
                    voice.tonePortaTarget = -1;
                } else {
                    voice.noteVal = dclamp(Tables.freqHzToNoteVal(voice.linearFreq), 0x20, 0xffff);
                }
                voice.basePitch = voice.noteVal;
                voice.amigaPeriod = -1.0;
            } else {
                int delta = target > voice.noteVal ? sp : -sp;
                voice.noteVal += delta;
                left = Math.abs(target - voice.noteVal);
                if ((delta > 0 && voice.noteVal >= target) || (delta < 0 && voice.noteVal <= target)) {
                    voice.noteVal = target;
                    voice.tonePortaTarget = -1;
                }
                voice.basePitch = voice.noteVal;
                voice.amigaPeriod = -1.0;
                voice.linearFreq = -1.0;
            }
            /* A portamento that arrives in the step it began with is a note
             * change (the legato chain of G $FFFF), not a bend; and so is one
             * whose first step leaves no more than half its own size to go: a
             * tracker's quick glide, a leap and then what was left (§8.8). */
            slid = true;
            arrived = voice.tonePortaTarget < 0;
            portaJump = underway ? arrived && voice.portaQuick : arrived || 2.0 * left <= sp;
            voice.portaUnderway = !arrived;
            voice.portaQuick = portaJump;
        } else {
            voice.portaUnderway = false;
            voice.portaQuick = false;
        }
        return (slid ? SLID : 0) | (portaJump ? PORTA_JUMP : 0);
    }

    /** A layer child's or an operator's tick: it takes its parent's pitch,
     *  level and place, and is let go with it. Without a parent it becomes a
     *  ghost, and an operator nothing: false = drop it. */
    private static boolean followParent(Engine e, Voice bg) {
        Voice parent = bg.fmOperator
            ? bg.fmParent
            : (bg.sourceChannel >= 0 && bg.sourceChannel < MAX_VOICES ? e.voices[bg.sourceChannel] : null);
        if (bg.fmOperator && (parent == null || !(parent.active || parent.ranOut) ||
            parent.fmRig == null || parent.fmRig.voices[0] != parent)) {
            bg.active = false;
            bg.fmOperator = false;
            bg.fmParent = null;
            return false;
        }
        if (parent == null || !(parent.active || bg.fmOperator)) {
            if (parent != null && !bg.keyOff && !bg.noteFading) {
                if (parent.keyOff) {
                    Envelope.keyOffNow(e, bg, false);
                } else if (parent.noteFading) {
                    bg.noteFading = true;
                }
            }
            bg.isLayerChild = false;
            bg.pitchGlide = PITCH_GLIDE_MOVE;
            bg.layerPitchMod = 0;
            bg.layerFixedNote = -1;
            return true;
        }
        if (bg.layerFixedNote >= 0) {
            bg.noteVal = bg.layerFixedNote; /* its excess is the trigger's */
        } else {
            /* The parent's pitch, whole, plus this entry's place against it;
             * what a note value cannot hold goes into the excess, as at the
             * trigger. */
            double full = parent.noteVal + parent.pitchExcess + bg.layerRelDetune;
            bg.noteVal = dclamp(full, 0x20, 0xffff);
            bg.pitchExcess = full - bg.noteVal;
        }
        bg.layerPitchMod = parent.pitchModDelta;
        bg.pitchGlide = parent.pitchGlide;
        bg.basePitch = bg.noteVal;
        bg.amigaPeriod = -1.0;
        bg.linearFreq = -1.0;
        if (parent.keyOff && !bg.keyOff) Envelope.keyOffNow(e, bg, false);
        if (parent.noteFading && !bg.noteFading) bg.noteFading = true;
        bg.channelVolume = parent.channelVolume;
        bg.channelVolumeSet = parent.channelVolumeSet;
        bg.channelPanSet = parent.channelPanSet;
        bg.noteVolume = parent.noteVolume;
        bg.rowVolume = parent.rowVolume;
        if (bg.fxSerial != 0) {         /* an effector's note: its part of the key's volume */
            bg.noteVolume = iclamp((int) js_round(parent.noteVolume * bg.fxVol), 0, e.volMax);
            bg.rowVolume = iclamp((int) js_round(parent.rowVolume * bg.fxVol), 0, e.volMax);
        }
        /* The lane's pan and elevation, the note's, plus the child's own offset
         * from the parent's layer. */
        bg.channelPan = parent.channelPan;
        bg.rowPan = parent.rowPan;
        bg.panbrelloOffset = parent.panbrelloOffset;
        bg.panAzimuth = parent.panAzimuth;
        bg.panElevation = parent.panElevation;
        bg.notePan = Spatial.boundNotePan(e, parent.notePan + bg.layerRelPan);
        bg.noteElevation = parent.noteElevation + bg.layerRelElevation;
        return true;
    }

    /** Q on lane vi: the note is struck again where it stands, a
     *  metainstrument's whole (spec §6 "The effects", step 13). What ran out of
     *  sample comes back with it — the lane's own voice, and the layers and
     *  operators the pool kept for it. That is ProTracker's and FastTracker
     *  2's, and one of the two deliberate exceptions to following Impulse
     *  Tracker, whose Q strikes nothing on a channel its sample's end has
     *  turned off. */
    private static void retriggerNote(Engine e, Voice voice, int vi) {
        /* Byte 186 bit 6: ghost the outgoing sound per its NNA first. */
        Trigger.retrigHandOff(e, voice, vi);
        restartVoice(e, voice);
        for (int i = 0; i < e.bgCount; i++) {
            Voice bg = e.bg[i];
            if (Spatial.isNotePart(e, bg, vi)) bg.isLayerChild = true;
            if (Spatial.isSoundingChild(e, bg, vi)) restartVoice(e, bg);
        }
        voice.noteVolume = Effects.applyRetrigVolMod(voice.noteVolume, voice.retrigVolMod, e.volStep, e.volMax);
        voice.rowVolume = voice.noteVolume;
    }

    /** Q's countdown on lane vi, Impulse Tracker's (IT_M_EFF.INC InitCommandQ,
     *  CommandQ): a note on the row, or a delayed one struck on this tick,
     *  loads it; any other tick of a Q row counts it down and strikes at 0. It
     *  stands still on rows without a Q and no note resets it. */
    private static void retriggerTick(Engine e, Voice voice, int vi) {
        if (voice.retrigActive && !voice.noteWasCut) {
            if (voice.retrigLoad) {
                voice.retrigCounter = voice.retrigInterval;
            } else if (--voice.retrigCounter <= 0) {
                voice.retrigCounter = voice.retrigInterval;
                if (voice.active || voice.ranOut) retriggerNote(e, voice, vi);
            }
        }
        voice.retrigLoad = false;
    }

    /** A fine slide's step still to be heard (§8.8): this tick's share of it,
     *  so the row's last tick lands on the note. True when there was any. */
    private static boolean fineSlideShare(Engine e, Voice v, boolean stepped) {
        int left = e.tickRate + e.finePatternDelayExtra - e.tickInRow;
        if (v.fineSlideLag == 0.0) return false;
        if (left <= 1 || stepped) v.fineSlideLag = 0.0;
        else v.fineSlideLag -= v.fineSlideLag / left;
        return true;
    }

    /** The voice's pitch and filter for the tick now starting: its note with
     *  what the effects laid over it, the auto-vibrato, the pitch envelope and
     *  the lane's controllers. */
    private static void composeVoice(Engine e, Voice v, double pitch) {
        Control.update(e, v);
        double finalPitch = dclamp(pitch + Envelope.advanceAutoVibrato(e, v) + pitchEnvDelta(v) + v.ctlPitch, 0x20, 0xffff);
        v.playbackRate = Sampler.computePlaybackRate(e, v, finalPitch, e.tuningRatio);
        if (v.snapPlaybackRate) v.currentPlaybackRate = v.playbackRate;     /* its first frame moves by it too */
        v.renderPitch = finalPitch;
        updateFilterCutoff(v);
        Filter.refreshVoiceFilter(e, v);
    }

    /** Whether a tick counts for the invert loop (S $F0xx) and for the funk
     *  repeat (Z $Ffxx), ProTracker's EFx: every tick but a row's first, and
     *  that one on the row of the command and on a pattern delay's repeats. */
    private static boolean efxTickCounts(Engine e, boolean onRow) {
        return e.tickInRow != 0 || e.patternDelayActive || onRow;
    }

    /** Invert loop (S $F0xx). */
    private static void invertLoopTick(Engine e) {
        for (int vi = 0; vi < MAX_VOICES; vi++) {
            Voice voice = e.voices[vi];
            if (voice.invertSpeed == 0 || !voice.active) continue;
            if (!efxTickCounts(e, voice.invertOnRow)) continue;
            Inst inst = e.instruments[voice.instrumentId];
            if (voice.activeSampleLoopEnd <= voice.activeSampleLoopStart) continue;
            voice.invertAccumulator += voice.invertSpeed;
            if (voice.invertAccumulator >= 0x80) {
                int loopLen = imax(voice.activeSampleLoopEnd - voice.activeSampleLoopStart, 1);
                voice.invertAccumulator = 0;
                voice.invertWritePos = (voice.invertWritePos + 1) % loopLen;
                inst.toggleInvertBit(voice.invertWritePos, loopLen);
            }
        }
    }

    /** Funk repeat (Z $Ffxx): the pointer the loop's next restart takes. */
    private static void funkRepeatTick(Engine e) {
        for (int vi = 0; vi < MAX_VOICES; vi++) {
            Voice voice = e.voices[vi];
            if (voice.funkSpeed == 0 || !voice.active) continue;
            if (!efxTickCounts(e, voice.funkOnRow)) continue;
            int mode = voice.activeLoopMode & 3;
            if (mode != 1 && mode != 2) continue;
            int loopStart = voice.activeSampleLoopStart;
            int loopLen = voice.activeSampleLoopEnd - loopStart;
            int sampleLen = voice.activeSampleLength;
            if (loopLen <= 0 || loopStart + loopLen > sampleLen) continue;
            voice.funkAccumulator = (voice.funkAccumulator + voice.funkSpeed) & 0xff;
            if ((voice.funkAccumulator & 0x80) != 0) {
                voice.funkAccumulator = 0;
                voice.funkWalk = funkWalkStep(voice.funkMode, voice.funkWalk, loopStart, loopLen, sampleLen);
                voice.funkPos = funkWalkPointer(e, voice.funkMode, voice.funkWalk, loopStart, loopLen, sampleLen);
            }
        }
    }

    /** The effects of the tick now STARTING (TAUD_ENGINE_SPEC.md §6 "The
     *  effects"), run at the boundary that starts it, after the row's events or
     *  the ones scheduled for it — where every classic tracker runs them. Which
     *  of them act on a row's first tick is Impulse Tracker's rule: the slides
     *  rest, the oscillators, the tremor and the retrigger do not. */
    static void applyTickEffects(Engine e) {
        if (e.fx != null) e.fx.tick(e);
        invertLoopTick(e);
        funkRepeatTick(e);

        for (int vi = 0; vi < MAX_VOICES; vi++) {
            Voice voice = e.voices[vi];
            int moved = 0;
            /* A slide moves nothing on a row's first tick, nor on the tick a
             * delayed note is struck: that is the note's first. */
            boolean sliding = e.tickInRow > voice.cellTick;
            boolean restarted = !voice.active;

            if (restarted) {
                retriggerTick(e, voice, vi);
                if (!voice.active) continue;
            }

            if (sliding) {
                moved = pitchMotionTick(e, voice);

                /* Volume slides (D coarse). */
                if (voice.volSlide != 0) {
                    voice.noteVolume = iclamp(voice.noteVolume + voice.volSlide * e.volStep, 0, e.volMax);
                    voice.rowVolume = voice.noteVolume;
                }
                if (voice.volColSlideUp != 0) {
                    voice.noteVolume = imin(voice.noteVolume + voice.volColSlideUp, e.volMax);
                    voice.rowVolume = voice.noteVolume;
                }
                if (voice.volColSlideDown != 0) {
                    voice.noteVolume = imax(voice.noteVolume - voice.volColSlideDown, 0);
                    voice.rowVolume = voice.noteVolume;
                }
                if (voice.nSlideDir != 0) {
                    voice.channelVolume = iclamp(voice.channelVolume + voice.nSlideDir * e.volStep, 0, e.volMax);
                }
                if (voice.panColSlideRight != 0) Spatial.applyNotePanSlide(e, voice, voice.panColSlideRight);
                if (voice.panColSlideLeft != 0) Spatial.applyNotePanSlide(e, voice, -voice.panColSlideLeft);
                if (voice.chanPanSlideRight != 0) Spatial.applyPanSlide(e, voice, voice.chanPanSlideRight);
                if (voice.chanPanSlideLeft != 0) Spatial.applyPanSlide(e, voice, -voice.chanPanSlideLeft);
                if (voice.spatialSlideActive) {
                    double[] step = new double[2];
                    Spatial.stepTowardTarget(voice.panAzimuth, voice.panElevation,
                        voice.spatialTargetAz, voice.spatialTargetEl, voice.mem.z / 8.0, step);
                    Spatial.applyPanSet(e, voice, step[0]);
                    voice.panElevation = step[1];
                }
            }

            /* Tremor (I): the phase this tick is in, then one tick of it gone.
             * The gate is this tick's: an ON tick plays the note volume again. */
            if (voice.tremorOn != 0) {
                int limit = voice.tremorPhaseOn ? voice.tremorOnTime : voice.tremorOffTime;
                if (voice.tremorTickInPhase >= limit) {
                    voice.tremorTickInPhase = 0;
                    voice.tremorPhaseOn = !voice.tremorPhaseOn;
                }
                voice.tremorTickInPhase++;
                voice.rowVolume = voice.tremorPhaseOn ? voice.noteVolume : 0;
            }

            /* The oscillators (H/U, R, Y) step, then are read, on every tick. */
            double pitchToMixer = voice.noteVal;
            if (voice.vibratoActive) {
                voice.vibratoLfoPos = Tables.advanceLfoPhase(voice.vibratoLfoPos, voice.mem.huSpeed);
                int sine = Tables.lfoSampleWide(e, voice.vibratoLfoPos, voice.vibratoWave, voice.vibratoSmooth);
                int pitchDelta = (sine * voice.mem.huDepth) >> (voice.vibratoFineShift - (voice.vibratoWide ? 2 : 0));
                pitchToMixer = dclamp(voice.noteVal + pitchDelta, 0x20, 0xffff);
            }

            boolean lagged = fineSlideShare(e, voice, voice.arpActive || voice.glissandoOn);
            if (lagged) pitchToMixer = dclamp(pitchToMixer + voice.fineSlideLag, 0x20, 0xffff);

            /* Glissando (S $1x). */
            if (voice.glissandoOn) {
                int semis = (int) trunc((pitchToMixer * 12 + 2048) / 4096);
                pitchToMixer = iclamp((semis * 4096) / 12, 0x20, 0xffff);
            }

            if (voice.tremoloActive) {
                voice.tremoloLfoPos = Tables.advanceLfoPhase(voice.tremoloLfoPos, voice.mem.rSpeed);
                int sine = Tables.lfoSampleWide(e, voice.tremoloLfoPos, voice.tremoloWave, voice.tremoloSmooth);
                int volDelta = (sine * voice.mem.rDepth) >> 9;
                voice.rowVolume = iclamp(voice.noteVolume + volDelta * e.volStep, 0, e.volMax);
            }

            if (voice.panbrelloActive) {
                int sine;
                if ((voice.panbrelloWave & 7) == LFO_WAVE_RANDOM) {
                    /* The speed is how many ticks a value is held; the phase
                     * counts them down (IT_M_EFF.INC CommandY). */
                    if (--voice.panbrelloLfoPos <= 0) {
                        voice.panbrelloLfoPos = voice.mem.ySpeed;
                        voice.panbrelloSmooth.last = Tables.lfoSampleWide(e, 0, voice.panbrelloWave, voice.panbrelloSmooth);
                    }
                    sine = voice.panbrelloSmooth.last;
                } else {
                    voice.panbrelloLfoPos = Tables.advanceLfoPhase(voice.panbrelloLfoPos, voice.mem.ySpeed);
                    sine = Tables.lfoSampleWide(e, voice.panbrelloLfoPos, voice.panbrelloWave, voice.panbrelloSmooth);
                }
                voice.panbrelloOffset = (sine * voice.mem.yDepth) >> 7;
            }                   /* and holds, till a note or a pan command (Spatial) */

            /* Arpeggio (J): a row's first tick is the note. */
            if (voice.arpActive) {
                int voiceIdx = (e.tickInRow - voice.cellTick) % 3;
                int arpDelta = voiceIdx == 1 ? voice.arpOff1 : voiceIdx == 2 ? voice.arpOff2 : 0;
                pitchToMixer = dclamp(voice.basePitch + arpDelta, 0x20, 0xffff);
                voice.lastArpVoice = voiceIdx;
            }

            if (!restarted) retriggerTick(e, voice, vi);

            if (e.fx != null) {         /* what an effector's controls make of the note */
                double gain = e.fx.gain(vi);
                pitchToMixer = dclamp(pitchToMixer + e.fx.pitch(vi), 0x20, 0xffff);
                if (gain != 1.0) {
                    int base = voice.tremorOn != 0 || voice.tremoloActive ? voice.rowVolume : voice.noteVolume;
                    voice.rowVolume = iclamp((int) js_round(base * gain), 0, e.volMax);
                }
            }

            voice.pitchModDelta = pitchToMixer - voice.noteVal;
            composeVoice(e, voice, pitchToMixer);
            /* A slide's step glides over the whole tick whatever its size, and a
             * change of note is over at once: a quick portamento's, and each of an
             * arpeggio's or a glissando's, the one back to the note included. */
            boolean stepped = voice.arpActive || voice.glissandoOn;
            voice.pitchGlide = stepped || voice.pitchStepped ? PITCH_GLIDE_NOTE
                             : lagged || moved == SLID ? PITCH_GLIDE_SLIDE
                             : moved != 0 ? PITCH_GLIDE_NOTE : PITCH_GLIDE_MOVE;
            voice.pitchStepped = stepped;
        }

        if (e.tickInRow > 0) {
            /* Tempo slide (T $00xx) and global volume slide (W coarse), once
             * per tick at the playhead level. */
            for (int vi = 0; vi < MAX_VOICES; vi++) {
                Voice voice = e.voices[vi];
                if (e.tickInRow <= voice.cellTick) continue;    /* its cell's own first tick */
                if (voice.tempoSlideDir != 0) {
                    int tempoByte = iclamp(e.bpm - 0x19 + voice.tempoSlideDir * voice.tempoSlideAmount, 0, 0xff);
                    e.bpm = iclamp(tempoByte + 0x19, 25, 280);
                }
                if (voice.wSlideDir != 0) {
                    e.globalVolume = iclamp(e.globalVolume + voice.wSlideDir * voice.wSlideAmount, 0, 0xff);
                }
            }
        }

        /* Release voices following their lane (Release): the lane's slides and
         * portamento, and a fine slide's step glided across the row, as the
         * lane's own voice has them — before the pass below, where an FM
         * release's operators read their rack's pitch. layerPitchMod carries
         * the glide's share (a follower is no layer child). */
        for (int i = 0; i < e.bgCount; i++) {
            Voice bg = e.bg[i];
            int moved = 0;
            if (!bg.active || !bg.relFollow) continue;
            if (e.tickInRow > e.voices[iclamp(bg.sourceChannel, 0, MAX_VOICES - 1)].cellTick) moved = pitchMotionTick(e, bg);
            boolean lagged = fineSlideShare(e, bg, false);
            bg.layerPitchMod = dclamp(bg.noteVal + bg.fineSlideLag, 0x20, 0xffff) - bg.noteVal;
            bg.pitchModDelta = bg.layerPitchMod;
            bg.pitchGlide = lagged || moved == SLID ? PITCH_GLIDE_SLIDE
                          : moved != 0 ? PITCH_GLIDE_NOTE : PITCH_GLIDE_MOVE;
        }

        /* The background voices: a layer child or an operator takes its
         * parent's pitch, level and place; a ghost keeps its own. */
        for (int i = e.bgCount - 1; i >= 0; i--) {
            Voice bg = e.bg[i];
            if (!bg.active) continue;
            if (bg.isLayerChild && !followParent(e, bg)) { e.bgRemoveAt(i); continue; }
            composeVoice(e, bg, bg.noteVal + bg.layerPitchMod);
        }
    }

    /** The clocks a tick moves on as it ENDS (§6 "The clocks"): the envelopes
     *  and the fadeout, each with the slope that glides it over the tick to
     *  come, the sample modifications, and the pool's housekeeping. A note
     *  struck at the boundary this runs before keeps its envelopes' first
     *  values for its first tick. */
    static void applyTrackerTick(Engine e) {
        double tickSec = 2.5 / e.bpm;
        double spt = e.rate * tickSec;

        Release.tick(e, tickSec);

        for (int vi = 0; vi < MAX_VOICES; vi++) {
            Voice voice = e.voices[vi];
            if (!voice.active && !voice.ranOut && voice.noteDelayTick < 0 && voice.noteActionTick < 0) continue;

            /* (Ahead of the fade, which may wait for the envelope's end:
             * Envelope.fading.) */
            Envelope.advanceEnvelope(e, voice, tickSec);
            voice.envVolStep = spt > 0.0 ? (voice.envVolume - voice.envVolMix) / spt : 0.0;
            /* The mixer glides fadeoutMix to the new value across the tick, so
             * the voice ends on the tick AFTER the multiplier reaches 0. (Out of
             * sample, the note's clocks go on: a Q strikes it where they are.) */
            if (voice.active || voice.ranOut) {
                if (Envelope.fading(voice)) {
                    int fadeStep = voice.activeFadeoutStep;
                    if (fadeStep > 0) {
                        if (voice.fadeoutVolume <= 0.0) voice.active = voice.ranOut = false;
                        else voice.fadeoutVolume = dmax(voice.fadeoutVolume - fadeStep / 1024.0, 0.0);
                    }
                }
                voice.fadeoutMixStep = spt > 0.0 ? (voice.fadeoutVolume - voice.fadeoutMix) / spt : 0.0;
                Envelope.advancePitchEnvelope(e, voice, tickSec);
                Envelope.advanceFilterEnvelope(e, voice, tickSec);
            }
        }

        /* PSG waveform auto-advance (§5.5.4): the tick's first quarter. The
         * mixer runs the other three at their own frames. */
        e.psgQuarter = 0;
        psgQuarterPass(e);

        /* Sample modification (notefx 2 / 3), lane-clocked. */
        for (int vi = 0; vi < MAX_VOICES; vi++) advanceSampleMod(e, e.voices[vi]);
        for (int i = 0; i < e.bgCount; i++) {
            if (e.bg[i].isLayerChild) advanceSampleMod(e, e.bg[i]);
        }

        /* Background voices: a ghost, a layer child, an operator, a release. */
        for (int i = e.bgCount - 1; i >= 0; i--) {
            Voice bg = e.bg[i];
            /* Out of sample, but still part of the note its lane sounds: it
             * waits there for a retrigger (Q), its clocks going on. */
            if (!bg.active && !Spatial.isParked(e, bg)) { e.bgRemoveAt(i); continue; }
            Envelope.advanceEnvelope(e, bg, tickSec);
            bg.envVolStep = spt > 0.0 ? (bg.envVolume - bg.envVolMix) / spt : 0.0;
            Envelope.advancePitchEnvelope(e, bg, tickSec);
            Envelope.advanceFilterEnvelope(e, bg, tickSec);
            /* Faded out on an EARLIER tick: its glide to silence is done. */
            boolean fading = Envelope.fading(bg);
            boolean fadedOut = fading && bg.fadeoutVolume <= 0.0;
            if (fading) {
                int fadeStep = bg.activeFadeoutStep;
                if (fadeStep > 0) bg.fadeoutVolume = dmax(bg.fadeoutVolume - fadeStep / 1024.0, 0.0);
            }
            bg.fadeoutMixStep = spt > 0.0 ? (bg.fadeoutVolume - bg.fadeoutMix) / spt : 0.0;
            if (fadedOut) {
                bg.active = false;
                e.bgRemoveAt(i);
            }
        }
    }
}
