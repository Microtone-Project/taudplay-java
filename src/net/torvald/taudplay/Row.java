/*
 * Row processing + cue advance — port of row.js (taudplay-c row.c).
 *
 * Copyright (C) 2026 CuriousTorvald. Licensed under the GNU Lesser General
 * Public License version 3 or later — see COPYING.LESSER.
 */
package net.torvald.taudplay;

import static net.torvald.taudplay.C.*;

final class Row {
    private Row() {}

    /** The argument an Int0..IntF marker on this row carries: the first `:`. */
    private static int interruptArgOf(Engine e, Cell row) {
        if (row.effect == OP_COLON) return row.effectArg & 0xffff;
        if (e.tsWideCells && row.effect2 == OP_COLON) return row.effectArg2 & 0xffff;
        return 0;
    }

    /** This row's S $Dxny argument (first slot wins), or -1. */
    private static int sDelayArg(Engine e, Cell row) {
        if (row.effect == OP_S && ((row.effectArg >> 12) & 0xf) == 0xd) return row.effectArg;
        if (e.tsWideCells && row.effect2 == OP_S && ((row.effectArg2 >> 12) & 0xf) == 0xd) return row.effectArg2;
        return -1;
    }

    /** This row's ditto (7 $xxyy) argument, the first slot's before the
     *  second's, or 0. */
    private static int dittoArg(Engine e, Cell row) {
        if (row.effect == OP_7 && row.effectArg != 0) return row.effectArg;
        if (e.tsWideCells && row.effect2 == OP_7) return row.effectArg2;
        return 0;
    }

    /** Whether the row's note is where a glide goes: a G or L in either slot. */
    private static boolean rowGlides(Engine e, Cell row) {
        return row.effect == OP_G || row.effect == OP_L ||
               (e.tsWideCells && (row.effect2 == OP_G || row.effect2 == OP_L));
    }

    private static void scheduleDxnyAction(Engine e, Voice v, int sArg) {
        if (sArg < 0) return;
        int y = sArg & 0xf;
        if (y == 0) return;
        v.noteActionTick = e.tickInRow + y;
        v.delayedAction = (sArg >> 4) & 0xf;
    }

    /** The patch an instrument byte re-binds a SOUNDING note to (no trigger:
     *  the byte alone, or a glide naming its instrument). It is the struck
     *  note's, not that of the pitch a slide has brought the lane to: a note
     *  bent into the next zone keeps its sample, as in FastTracker 2 and
     *  Impulse Tracker, which go by the key (IT_MUSIC.ASM PreInitCommand reads
     *  the channel's Nte). It takes no turn. In round robin and random (§9.11)
     *  a note re-bound to the instrument it is playing keeps the alternative it
     *  sounds, when that one still contains it, rather than the next turn's;
     *  first match is the first patch, as always. */
    private static Patch rebindPatch(Engine e, Voice v, int instId, int vol) {
        Inst inst = e.instruments[instId];
        Patch cur;
        if (inst.patchMode != Inst.PATCH_MODE_FIRST && v.active && v.instrumentId == instId &&
                (cur = Inst.patchAt(inst, v.activePatchIndex)) != null && !cur.fallback &&
                PitchExt.pitchInRange(v.struckNote, cur.pitchStart, cur.dLo, cur.pitchEnd, cur.dHi) &&
                PitchExt.volInRange(vol, cur.volumeStart, cur.vLo, cur.volumeEnd, cur.vHi)) {
            return cur;
        }
        return Inst.resolvePatch(inst, v.struckNote, vol);
    }

    /** An instrument number holds the note that sounds: at `volume`, its key-off
     *  and its fade undone. */
    private static void holdNoteAt(Voice v, int volume) {
        v.noteVolume = volume;
        v.rowVolume = volume;
        v.keyOff = false;
        v.noteFading = false;
        v.fadeoutVolume = 1.0;
        v.fadeoutMix = 1.0;
        v.fadeoutMixStep = 0.0;
    }

    /** "Instrument byte without retrigger" (no-note-inst and porta+inst rows). */
    private static void applyInstrumentChange(Engine e, Voice v, Inst newInst, Patch newPatch,
                                              boolean reAttack, boolean mayCarry) {
        Trigger.applyActiveSample(v, newInst, newPatch);
        Loops.start(v);
        v.invertWritePos = 0;       /* ProTracker's sample number, with a note or without (§8.4) */
        /* A formant instrument sung from a chip instrument takes the chip's
         * C2SPD where its sample's rate would be, as on a trigger. */
        Inst formantChip = newInst.formant != null ? Formant.chipSource(e, newInst) : null;
        if (formantChip != null) v.activeSamplingRate = Formant.chipRate(formantChip);
        /* An OPL voice takes the new patch onto the channel it is sounding; on
         * a porta row the instrument byte re-attacks its envelopes without
         * restarting the phase (§5.5.2). A sampled note handed an OPL
         * instrument gets a fresh channel, keyed at the note it is already
         * playing. */
        if (newInst.opl != null && v.opl != null) {
            v.opl.patch = newInst.opl;
            v.opl.gen = -1;
            if (reAttack) Opl.reattack(v.opl);
        } else if (newInst.opl != null) {
            v.opl = v.oplStore();
            v.opl.init();
            Opl.keyOn(v.opl, newInst.opl, false);
        } else {
            v.opl = null;
        }
        /* A PSG pair takes a new patch the same way, its internal status kept. */
        if (newInst.psg != null && v.psg != null) {
            v.psg.patch = newInst.psg;
            v.psg.gen = -1;
            if (reAttack) Psg.reattack(v.psg);
        } else if (newInst.psg != null) {
            v.psg = v.psgStore();
            v.psg.init();
            Psg.keyOn(v.psg, newInst.psg, false);
        } else {
            v.psg = null;
        }
        /* A formant voice keeps saying its syllable under the new record's
         * tract; a sampled note handed one starts its tract at the vowel. Its
         * source follows the record, a chip channel taking a new patch where
         * it stands.
         *
         * A LYRIC instrument's byte starts its lyrics over. The tract it hands
         * over is the syllable the note is already singing, when that is one
         * of this instrument's; otherwise its first syllable. */
        FormantPatch tract = newInst.formant;
        if (newInst.lyric != null) {
            FormantPatch cur = v.formant != null ? v.formant.patch : null;
            v.lyricPos = 0;
            tract = cur != null && cur.lyricOf == newInst.formant ? cur : newInst.lyric[0];
        }
        if (newInst.formant != null && v.formant != null) {
            Formant.relatch(e, v.formant, tract);
            Formant.relatchSource(v.formant, formantChip);
        } else if (newInst.formant != null) {
            v.formant = v.formantStore();
            v.formant.init();
            Formant.startAtVowel(e, v.formant, tract, false);
            Formant.keySource(v.formant, formantChip);
        } else {
            v.formant = null;
        }
        holdNoteAt(v, Trigger.rowVolumeFromDefault(newInst, newPatch, e.volMax));
        if (!reAttack) return;
        if (!(mayCarry && Envelope.envCarry(v.activeVolEnvLoop))) {
            v.envIndex = 0;
            v.envTimeSec = 0.0;
            v.envVolume = dclamp(v.activeVolEnv[0].value / (double) v.activeVolEnvMax, 0.0, 1.0);
        }
        v.hasPanEnv = Envelope.envPresent(v.activePanEnvLoop);
        if (!(mayCarry && Envelope.envCarry(v.activePanEnvLoop))) {
            v.envPanIndex = 0;
            v.envPanTimeSec = 0.0;
            v.envPan = v.activePanEnv[0].value / 255.0;
        }
        Envelope.PfBox box = e.pfBox;
        if (!v.hasPitchEnv) {
            v.envPitchValue = PITCH_ENV_REST; v.envPitchIndex = 0; v.envPitchTimeSec = 0.0;
        } else if (!(mayCarry && Envelope.envCarry(v.activePitchEnvLoop))) {
            v.envPitchValue = Envelope.seedPfRole(v.activePitchEnv, v.activePitchEnvLoop, v.activePitchEnvSustain, box);
            v.envPitchIndex = box.idx;
            v.envPitchTimeSec = box.time;
        }
        if (!v.hasFilterEnv) {
            v.envFilterValue = 0.5; v.envFilterIndex = 0; v.envFilterTimeSec = 0.0;
        } else if (!(mayCarry && Envelope.envCarry(v.activeFilterEnvLoop))) {
            v.envFilterValue = Envelope.seedPfRole(v.activeFilterEnv, v.activeFilterEnvLoop, v.activeFilterEnvSustain, box);
            v.envFilterIndex = box.idx;
            v.envFilterTimeSec = box.time;
        }
    }

    private static int cueRowLimit(Cell.Cue c) {
        int a = c.inst0.type == INST_PATLEN || c.inst0.type == INST_HALTAT ? c.inst0.rows : 64;
        int b = c.inst1.type == INST_PATLEN || c.inst1.type == INST_HALTAT ? c.inst1.rows : 64;
        return imin(a, b);
    }

    /** Whether either slot holds the plumbing command Z `arg`. */
    private static boolean rowSays(Engine e, Cell row, int arg) {
        return (row.effect == OP_Z && row.effectArg == arg) ||
               (e.tsWideCells && row.effect2 == OP_Z && row.effectArg2 == arg);
    }

    private static final int PLUMB_TAKE_SAMPLE = 0xd100;    /* the row's instrument, without a strike */
    private static final int PLUMB_AT_ONCE = 0xd110;        /* …instrument numbers act on their row again */
    private static final int PLUMB_AT_LOOP = 0xd111;        /* …and from here on at the end of the loop */
    private static final int PLUMB_KEEP_ENVELOPES = 0xdfff; /* the row's note keeps the envelopes, key-off and fade of the one that sounds */

    /** `v`'s sample has changed under it (from one of `wasRate`, `wasDetune`)
     *  and its rate has not: the lane's pitch moves to the note at which the
     *  new sample runs as fast. Returns how far. */
    private static double keepRate(Voice v, int wasRate, double wasDetune) {
        if (wasRate <= 0 || v.activeSamplingRate <= 0) return 0.0;
        double shift = 4096.0 * js_log2((double) wasRate / v.activeSamplingRate) + wasDetune - v.activeSampleDetune;
        v.noteVal = dclamp(v.noteVal + shift, 0x20, 0xffff);
        v.basePitch = v.noteVal;
        v.amigaPeriod = -1.0;
        v.linearFreq = -1.0;
        return shift;
    }

    /** Z $D100: `v`, sounding on, plays the sample its instrument has for the
     *  note — its patch, from its start — at the rate the last one ran at. What
     *  changes is where the lane's pitch stands: the note at which the new
     *  sample runs as fast. (Impulse Tracker's glide onto another sample:
     *  InitCommandG16 loads it and leaves the frequency, IT_M_EFF.INC.)
     *  `wasRate`, `wasDetune`: the sample it leaves. */
    private static void takeSample(Engine e, Voice v, int wasRate, double wasDetune) {
        if (v.opl != null || v.psg != null || v.formant != null) return;    /* no sample to start */
        keepRate(v, wasRate, wasDetune);
        Tick.restartVoice(e, v);
    }

    /** Whether the sample of `inst`, or of its `patch`, goes round for this voice. */
    private static boolean goesRound(Voice v, Inst inst, Patch patch) {
        int mode = patch != null ? patch.loopMode : inst.loopMode;
        return ((mode & 3) == 1 || (mode & 3) == 2) && !((mode & 0x04) != 0 && v.keyOff);
    }

    /** Z $D111: the instrument that waits comes in on `v`. `over` ≥ 0 is the
     *  end of the pass it waited for, that many frames gone by: its sample
     *  plays on from its LOOP, as the Amiga reads the pointers ProTracker has
     *  left it, or if it has none nothing does, and the instrument goes on
     *  waiting (false: the voice runs out). `over` < 0 is a restart, which has
     *  it whole and sets the playhead itself. The rate stands, so the lane's
     *  pitch moves with the sample's own, and with it the note a glide is on
     *  its way to. */
    static boolean takeWaiting(Engine e, Voice v, double over) {
        Inst inst = e.instruments[v.takeInst];
        Patch patch = Inst.resolvePatch(inst, v.takeNote >= 0.0 ? v.takeNote : v.struckNote,
                                        Trigger.zoneVol(e, v.noteVolume));
        int wasRate = v.activeSamplingRate;
        double wasDetune = v.activeSampleDetune;
        if (over >= 0.0 && !goesRound(v, inst, patch)) return false;
        if (v.takeNote >= 0.0) v.struckNote = v.takeNote;   /* the key of the sample there is now */
        v.instrumentId = v.takeInst;
        v.takeInst = 0;
        v.layerInst = 0;        /* no longer a layer's note (§12.4 Routing) */
        Trigger.applyActiveSample(v, inst, patch);
        Loops.start(v);
        v.funkPos = -1;
        v.funkWindow = -1;
        v.modFunkWindow = -1;
        double shift = keepRate(v, wasRate, wasDetune);
        if (v.tonePortaTarget >= 0) v.tonePortaTarget = dclamp(v.tonePortaTarget + shift, 0x20, 0xffff);
        if (over >= 0.0) {
            v.samplePos = v.activeSampleLoopStart +
                fmod(over, dmax(v.activeSampleLoopEnd - v.activeSampleLoopStart, 1.0));
            v.forward = true;
        }
        return true;
    }

    /** An instrument number on a lane under Z $D111: its volume counts now, the
     *  instrument from the end of the loop on. A voice out of sample, or on an
     *  instrument without one, has no loop to wait for. `note`: the row's, or −1. */
    private static void waitForLoop(Engine e, Voice v, int instId, double note) {
        Inst inst = e.instruments[instId];
        Patch patch = Inst.resolvePatch(inst, note >= 0.0 ? note : v.struckNote, Trigger.zoneVol(e, v.noteVolume));
        v.takeInst = instId;
        v.takeNote = note;
        v.invertWritePos = 0;
        holdNoteAt(v, Trigger.rowVolumeFromDefault(inst, patch, e.volMax));
        if ((v.ranOut || v.activeSampleLength <= 0 || v.activeSamplingRate <= 0) && takeWaiting(e, v, 0.0)) {
            Tick.wakeVoice(e, v);
        }
    }

    /** Whether the row's instrument number waits so: a sampled note's, for
     *  another sample's instrument. */
    private static boolean numberWaits(Engine e, Voice v, int instId) {
        Inst inst = e.instruments[instId];
        return v.takesAtLoop && instId != 0 && (v.active || v.ranOut) && !v.metaForeground && v.fmRig == null &&
            v.opl == null && v.psg == null && v.formant == null &&
            !inst.isMeta() && !inst.isChip() && inst.formant == null;
    }

    /** An instrument number beside a key-off, a cut, a fade or another sentinel
     *  is the next note's; of the one let go it sets the volume, as FastTracker 2
     *  (getNewNote) and Impulse Tracker (InitNoCommand7) do, and undoes nothing. */
    private static void numberBesideSentinel(Engine e, Voice v, Inst inst) {
        if (inst.isMeta()) return;      /* it has no one volume */
        v.noteVolume = Trigger.rowVolumeFromDefault(inst,
            Inst.resolvePatch(inst, v.struckNote, Trigger.zoneVol(e, v.noteVolume)), e.volMax);
        v.rowVolume = v.noteVolume;
        if (inst.lyric != null) v.lyricPos = 0;     /* every number starts the lyrics over */
    }

    /** What lane vi's cell does as it begins: the row's first tick, or the tick
     *  its S $Dx names. `again` is a pattern delay's repetition of a cell
     *  without one. */
    private static void beginCell(Engine e, int vi, Cell row, boolean again) {
        Voice voice = e.voices[vi];
        int sArg = sDelayArg(e, row), ext1 = 0, ext2 = 0;
        boolean hasExt1 = false, hasExt2 = false;

        voice.cellTick = e.tickInRow;
        voice.strikeKeeps = rowSays(e, row, PLUMB_KEEP_ENVELOPES);
        boolean take = rowSays(e, row, PLUMB_TAKE_SAMPLE) && voice.active && !voice.metaForeground && voice.fmRig == null;
        if (rowSays(e, row, PLUMB_AT_LOOP)) voice.takesAtLoop = true;
        else if (rowSays(e, row, PLUMB_AT_ONCE)) voice.takesAtLoop = false;
        boolean waits = !take && numberWaits(e, voice, row.instrment);

        /* ── Controllers (! @ # $ % ^): before the note, which is struck, or
         * let go, under them ── */
        Control.row(e, vi, row);
        if (e.fx != null) e.fx.cell(e, vi, row, again);

        /* ── Note ── */
        boolean toneG = rowGlides(e, row);
        double note = row.noteValue();
        /* The number is the lane's from here on, a metainstrument's too, which
         * changes nothing of a note it does not strike. */
        if (!again && row.instrment != 0) voice.laneInst = row.instrment;

        /* A pattern delay's repetition re-runs the row's tick-0 events but
         * strikes nothing (spec §2.1 step 1; Impulse Tracker runs a repeat's
         * effects alone, IT_MUSIC.ASM UpdateEffectData, and FT2 reads notes only
         * when its delay counter is 0): no note, sentinel, interrupt or
         * instrument byte acts again. A row under a note delay is the exception
         * — S $Dx plays its cell on every repetition — and so is the row's
         * S $D0ny action, a tick event. */
        if (again) {
            scheduleDxnyAction(e, voice, sArg);
        } else if (note == 0x0000) {
            /* (The first slot's alone: a compiler puts a slide beside a lone
             * number in the second, where it bends the note and strikes nothing.) */
            boolean pitchFx = row.effect == OP_E || row.effect == OP_F || row.effect == OP_G;
            if (waits) {
                waitForLoop(e, voice, row.instrment, -1.0);
            } else if (row.instrment != 0 && pitchFx && voice.noteVal >= 0x20 && !take) {
                int trigVol = row.volumeEff == 0 ? row.volume : -1;
                Trigger.applyDuplicateCheck(e, vi, row.instrment, voice.noteVal);
                Trigger.maybeSpawnBackgroundForNna(e, voice, vi, row.instrment);
                Trigger.triggerMetaOrNote(e, voice, vi, voice.noteVal, row.instrment, trigVol, false);
            } else if (row.instrment != 0 && !e.instruments[row.instrment].isMeta()) {
                int wasRate = voice.activeSamplingRate;
                double wasDetune = voice.activeSampleDetune;
                Patch newPatch = rebindPatch(e, voice, row.instrment, Trigger.zoneVol(e, voice.noteVolume));
                voice.instrumentId = row.instrment;
                voice.takeInst = 0;
                voice.layerInst = 0;    /* no longer a layer's note (§12.4 Routing) */
                applyInstrumentChange(e, voice, e.instruments[voice.instrumentId], newPatch, false, false);
                if (take) takeSample(e, voice, wasRate, wasDetune);
            }
            scheduleDxnyAction(e, voice, sArg);
        } else if (note == 0x0001) {
            /* (`^` names a tick of the row; a cell S $Dx held back has had its wait.) */
            if (voice.keyOffDelay > 0 && voice.cellTick == 0) voice.keyOffTick = voice.keyOffDelay;
            else Envelope.keyOff(e, voice, false);
            scheduleDxnyAction(e, voice, sArg);
        } else if (note == 0x0002) {
            Release.fire(e, voice);
            Sampler.startCutRamp(e, voice);
            Trigger.cutLayerChildren(e, vi);
            scheduleDxnyAction(e, voice, sArg);
        } else if (note == 0x0004) {
            Sampler.startFastFade(e, voice);
            scheduleDxnyAction(e, voice, sArg);
        } else if (note == 0x0003) {
            Release.fire(e, voice);
            voice.noteFading = true;
            scheduleDxnyAction(e, voice, sArg);
        } else if (note >= 0x0005 && note <= 0x000f) {
            /* reserved sentinel range */
        } else if (note >= 0x0010 && note <= 0x001f) {
            int k = (int) note - 0x0010;
            e.pendingInterrupts |= 1 << k;
            e.interruptArgs[k] = interruptArgOf(e, row) & 0xffff;
        } else {
            if (toneG && (voice.active || (waits && voice.ranOut))) {
                voice.tonePortaTarget = voice.metaForeground && voice.layerFixedNote >= 0
                    ? -1
                    : dclamp(note + voice.metaForegroundDetune, 0x20, 0xffff);
                Release.followGlide(e, vi, note);
                if (waits) {
                    waitForLoop(e, voice, row.instrment, note);
                } else if (row.instrment != 0 && !e.instruments[row.instrment].isMeta()) {
                    boolean mayCarry = !voice.keyOff && !voice.noteFading && row.instrment == voice.instrumentId;
                    int wasRate = voice.activeSamplingRate;
                    double wasDetune = voice.activeSampleDetune;
                    Inst newInst = e.instruments[row.instrment];
                    int vol = Trigger.zoneVol(e, voice.noteVolume);
                    Patch newPatch = take ? Inst.resolvePatch(newInst, note, vol)
                                          : rebindPatch(e, voice, row.instrment, vol);
                    voice.instrumentId = row.instrment;
                    voice.takeInst = 0;
                    voice.layerInst = 0;    /* no longer a layer's note (§12.4 Routing) */
                    applyInstrumentChange(e, voice, newInst, newPatch, true, mayCarry);
                    if (take) {
                        voice.struckNote = note;    /* the key of the sample it takes */
                        takeSample(e, voice, wasRate, wasDetune);
                    }
                }
                /* A glide triggers nothing, but its row's S $Dxny action is
                 * still the row's: $n, $y ticks after tick $x. */
                scheduleDxnyAction(e, voice, sArg);
            } else if (toneG && row.instrment == 0 && Release.following(e, vi)) {
                /* The lane's note was let go, and sounds on through its release
                 * (§5.10): a portamento of that note, which bends the release
                 * and strikes nothing. */
                Release.followGlide(e, vi, note);
                scheduleDxnyAction(e, voice, sArg);
            } else {
                int trigVol = row.volumeEff == 0 ? row.volume : -1;
                Trigger.applyDuplicateCheck(e, vi, row.instrment, note);
                Trigger.maybeSpawnBackgroundForNna(e, voice, vi, row.instrment);
                /* toneG here = a G/L on a silent lane: it triggers, but as a
                 * glide (a lyric instrument's syllable, Trigger.lyricTrigger). */
                if (e.fx == null || toneG || !e.fx.strike(e, vi, note, row.instrment, trigVol)) {
                    Trigger.triggerMetaOrNote(e, voice, vi, note, row.instrment, trigVol, toneG);
                }
                scheduleDxnyAction(e, voice, sArg);
            }
        }

        if (e.fx != null) e.fx.commands(e, vi);
        if (!again && row.instrment != 0 && note != 0x0000 && note < 0x0020) {
            numberBesideSentinel(e, voice, e.instruments[row.instrment]);
        }

        /* Q counts from a note on its row (Tick.retriggerTick). */
        voice.retrigLoad = note >= 0x0020 && !again;

        /* ── Volume / pan columns ── a pattern delay's repetition keeps their
         * running slides and takes no SET and no fine slide again (Impulse
         * Tracker: IT_MUSIC.ASM UpdateEffectData re-runs the effect alone). */
        if (!again || row.volumeEff == 1 || row.volumeEff == 2) {
            Trigger.applyVolColumn(e, voice, row.volume, row.volumeEff);
        }
        if (!again || row.panEff == 1 || row.panEff == 2) {
            if (e.tsWideCells) Trigger.applyPanColumnWide(e, voice, row);
            else Trigger.applyPanColumn(e, voice, row.pan, row.panEff);
        }

        /* ── Effect columns (a `:` hands its argument to the other slot) ── */
        if (e.tsWideCells) {
            if (row.effect == OP_COLON && row.effect2 != OP_COLON) { ext2 = row.effectArg; hasExt2 = true; }
            else if (row.effect2 == OP_COLON && row.effect != OP_COLON) { ext1 = row.effectArg2; hasExt1 = true; }
        }
        Effects.applyEffectRow(e, voice, vi, row.effect, row.effectArg, ext1, hasExt1);
        Release.followEffect(e, voice, vi, row.effect);
        if (e.tsWideCells && row.effect2 != 0) {
            Effects.applyEffectRow(e, voice, vi, row.effect2, row.effectArg2, ext2, hasExt2);
            Release.followEffect(e, voice, vi, row.effect2);
        }
    }

    /** Whether a cell under S $Dx has anything to hold back beside its action. */
    private static boolean cellWaits(Engine e, Cell row) {
        boolean own1 = row.effect == OP_S && ((row.effectArg >> 12) & 0xf) == 0xd;
        int other = own1 ? (e.tsWideCells ? row.effect2 : OP_NONE) : row.effect;
        return row.noteValue() != 0.0 || row.instrment != 0 || other != OP_NONE ||
               row.volumeEff == 0 || row.volume != 0 ||
               row.panEff == 0 || (e.tsWideCells ? row.azimuth : row.pan) != 0;
    }

    /** The cell lane vi's S $Dx held back, on its tick: THE ROW IS DELAYED,
     *  note, instrument, columns and the other effect alike (Impulse Tracker's
     *  SDx, which reads nothing of a cell until then: IT_M_EFF.INC
     *  InitCommandSDx). */
    static void beginDelayedCell(Engine e, int vi) {
        e.voices[vi].noteDelayTick = -1;
        beginCell(e, vi, e.voices[vi].delayedCell, false);
    }

    /** Row `n` says `7 $xxyy` (`arg`; 0 is none): the $xx rows before it, $yy
     *  times over from here on. One with nothing to repeat leaves the last one
     *  standing. */
    private static void armDitto(Voice voice, int arg, int n, int patLen) {
        int length = (arg >> 8) & 0xff, repeats = arg & 0xff;
        if (length == 0 || repeats == 0 || length > n) return;
        voice.dittoSourceStart = n - length;
        voice.dittoLength = length;
        voice.dittoEndRow = imin(n + length * repeats - 1, patLen - 1);
        voice.dittoActive = true;
    }

    /** What a row under a ditto plays: its own cell `raw`, each field it leaves
     *  empty taken from the row it repeats, `src`. The two effect slots are a
     *  field each, a `7` in either as good as none. A `:` belongs to the command
     *  beside it: the source's come as a pair, and only where the row has no
     *  effect of its own. */
    private static Cell dittoCell(Engine e, Cell raw, Cell src) {
        boolean wide = e.tsWideCells;
        boolean volIsSet = !(raw.volumeEff == 3 && raw.volume == 0);
        boolean panIsSet = wide ? !(raw.panEff == 3 && raw.azimuth == 0 && raw.elevation == 0)
                                : !(raw.panEff == 3 && raw.pan == 0);
        /* A slot is written where any of it is: `0 $xxxx` is a command that does
         * nothing, and says so in the place of the source's. */
        boolean own1 = (raw.effect != 0 || raw.effectArg != 0) && !(raw.effect == OP_7 && raw.effectArg != 0);
        boolean own2 = wide && (raw.effect2 != 0 || raw.effectArg2 != 0) && !(raw.effect2 == OP_7 && raw.effectArg2 != 0);
        boolean paired = wide && (src.effect == OP_COLON || src.effect2 == OP_COLON);
        boolean lends = !(paired && (own1 || own2));
        /* The note travels whole: its word and its sixteenths. */
        Cell note = raw.note != 0 ? raw : src;
        Cell vol = volIsSet ? raw : src, pan = panIsSet ? raw : src;

        Cell out = new Cell();
        out.copyFrom(raw);
        out.note = note.note;
        out.noteFine = note.noteFine;
        out.noteFrac = note.noteFrac;
        out.instrment = raw.instrment != 0 ? raw.instrment : src.instrment;
        out.volume = vol.volume;
        out.volumeEff = vol.volumeEff;
        out.pan = pan.pan;
        out.panEff = pan.panEff;
        out.azimuth = pan.azimuth;
        out.elevation = pan.elevation;
        if (!own1) {
            boolean from = lends && src.effect != OP_7;
            out.effect = from ? src.effect : 0;
            out.effectArg = from ? src.effectArg : 0;
        }
        if (!own2) {
            boolean from = wide && lends && src.effect2 != OP_7;
            out.effect2 = from ? src.effect2 : 0;
            out.effectArg2 = from ? src.effectArg2 : 0;
        }
        return out;
    }

    static void applyTrackerRow(Engine e) {
        Cell.Cue cue = e.cueAt(e.cuePos);
        int channels = e.channelCount();
        if (!e.patternDelayActive) e.sexWinningChannel = -1;
        e.finePatternDelayExtra = 0;

        for (int vi = 0; vi < channels; vi++) {
            int patNum = cue.raw[vi] & 0x7fff;
            Cell row;

            if (patNum == PATTERN_EMPTY) continue;
            int patIdx = iclamp(patNum, 0, NUM_PATTERNS - 1);
            Cell[] rows = e.patternRead(patIdx);
            Cell rawRow = rows[e.rowIndex];
            Voice voice = e.voices[vi];

            /* ── Pattern Ditto (effect 7) row-time expansion ── */
            int n = e.rowIndex;
            armDitto(voice, dittoArg(e, rawRow), n, cueRowLimit(cue));

            int dittoArmRow = voice.dittoSourceStart + voice.dittoLength;
            if (voice.dittoActive && n >= dittoArmRow && n <= voice.dittoEndRow) {
                int rel = (n - voice.dittoSourceStart) % voice.dittoLength;
                row = dittoCell(e, rawRow, rows[voice.dittoSourceStart + rel]);
            } else {
                row = rawRow;
            }

            /* Reset per-row transient state. */
            voice.cutAtTick = -1;
            voice.noteDelayTick = -1;
            voice.noteActionTick = -1;
            voice.delayedAction = -1;
            voice.slideMode = 0;
            voice.slideArg = 0;
            voice.volSlide = 0;
            voice.invertOnRow = voice.funkOnRow = false;
            voice.arpActive = false;
            voice.tremorOn = 0;
            voice.vibratoActive = false;
            voice.tremoloActive = false;
            voice.panbrelloActive = false;
            voice.retrigActive = false;
            voice.cellTick = 0;
            voice.keyOffTick = -1;
            voice.keyOffDelay = -1;
            voice.rowRelVel = -1;
            voice.retrigLoad = false;
            voice.strikeKeeps = false;
            Release.followRowStart(e, vi);
            voice.tempoSlideDir = 0;
            voice.wSlideDir = 0;
            voice.volColSlideUp = 0; voice.volColSlideDown = 0;
            voice.panColSlideRight = 0; voice.panColSlideLeft = 0;
            voice.chanPanSlideRight = 0; voice.chanPanSlideLeft = 0;
            voice.spatialSlideActive = false;
            voice.nSlideDir = 0;
            voice.rowEffect = row.effect;
            voice.rowEffectArg = row.effectArg;
            voice.rowVolume = voice.noteVolume;

            int sArg = sDelayArg(e, row);
            int delay = sArg < 0 ? 0 : (sArg >> 8) & 0xf;
            if (delay == 0) {
                beginCell(e, vi, row, e.patternDelayActive);
            } else if (cellWaits(e, row)) {
                voice.noteDelayTick = delay;
                if (voice.delayedCell == null) voice.delayedCell = new Cell();
                voice.delayedCell.copyFrom(row);
            } else if ((sArg & 0xf) != 0) {     /* its action alone, for the note that sounds */
                voice.noteActionTick = delay + (sArg & 0xf);
                voice.delayedAction = (sArg >> 4) & 0xf;
            }
        }
    }

    private static boolean cueIsHalt(Cell.Cue c) {
        return c.inst0.type == INST_HALT || c.inst0.type == INST_HALTAT ||
               c.inst1.type == INST_HALT || c.inst1.type == INST_HALTAT;
    }

    private static final Cell.PlayInst NOP = new Cell.PlayInst(INST_NOP, 0, 0);

    private static Cell.PlayInst cueFlowInstruction(Cell.Cue c) {
        int t0 = c.inst0.type, t1 = c.inst1.type;
        if (t0 == INST_GOBACK || t0 == INST_SKIP || t0 == INST_JUMP) return c.inst0;
        if (t1 == INST_GOBACK || t1 == INST_SKIP || t1 == INST_JUMP) return c.inst1;
        return NOP;
    }

    private static void advanceTrackerCue(Engine e) {
        Cell.Cue cue = e.cueAt(e.cuePos);
        if (cueIsHalt(cue)) { e.isPlaying = false; return; }
        Cell.PlayInst instr = cueFlowInstruction(cue);
        switch (instr.type) {
        case INST_GOBACK: e.cuePos = imax(e.cuePos - instr.arg, 0); break;
        case INST_SKIP: e.cuePos = imin(e.cuePos + instr.arg, NUM_CUES - 1); break;
        case INST_JUMP: e.cuePos = iclamp(instr.arg, 0, NUM_CUES - 1); break;
        default: e.cuePos = imin(e.cuePos + 1, NUM_CUES - 1); break;
        }
        e.position = e.cuePos;
    }

    static void reconstructDittoState(Engine e, int startRow) {
        Cell.Cue cue = e.cueAt(e.cuePos);
        int patLen = cueRowLimit(cue);
        int limit = imin(startRow, patLen);
        int channels = e.channelCount();
        for (int vi = 0; vi < channels; vi++) {
            Voice voice = e.voices[vi];
            voice.dittoActive = false;
            voice.dittoSourceStart = 0;
            voice.dittoLength = 0;
            voice.dittoEndRow = 0;
            int patNum = cue.raw[vi] & 0x7fff;
            if (patNum == PATTERN_EMPTY) continue;
            Cell[] rows = e.patternRead(iclamp(patNum, 0, NUM_PATTERNS - 1));
            for (int n = 0; n < limit; n++) armDitto(voice, dittoArg(e, rows[n]), n, patLen);
        }
    }

    private static void resetPatternLoopState(Engine e) {
        for (int i = 0; i < MAX_VOICES; i++) {
            Voice v = e.voices[i];
            v.loopStartRow = 0;
            v.loopCount = 0;
            v.dittoActive = false;
            v.dittoSourceStart = 0;
            v.dittoLength = 0;
            v.dittoEndRow = 0;
        }
    }

    /** Advance to the next row: pending B/C jumps and pattern-delay repeats. */
    static void advanceRow(Engine e) {
        advanceRowPosition(e);
        applyTrackerRow(e);
    }

    /** advanceRow's first half: move to the row that plays next — the same
     *  row again while a pattern delay repeats it, else wherever a pending
     *  jump or the cue's end sends it — without applying it. */
    static void advanceRowPosition(Engine e) {
        if (e.patternDelayRemaining > 0) {
            e.patternDelayRemaining--;
            e.patternDelayActive = true;
            return;
        }
        e.patternDelayActive = false;

        int pendingB = e.pendingOrderJump;
        int pendingC = e.pendingRowJump;
        boolean pendingLocal = e.pendingRowJumpLocal;
        e.pendingOrderJump = -1;
        e.pendingRowJump = -1;
        e.pendingRowJumpLocal = false;

        if (pendingB >= 0) {
            e.cuePos = imin(pendingB, NUM_CUES - 1);
            e.rowIndex = pendingC >= 0 ? pendingC : 0;
            e.position = e.cuePos;
            resetPatternLoopState(e);
        } else if (pendingC >= 0 && pendingLocal) {
            e.rowIndex = iclamp(pendingC, 0, 63);
        } else if (pendingC >= 0) {
            advanceTrackerCue(e);
            e.rowIndex = iclamp(pendingC, 0, 63);
            resetPatternLoopState(e);
        } else {
            e.rowIndex++;
            if (e.rowIndex >= cueRowLimit(e.cueAt(e.cuePos))) {
                e.rowIndex = 0;
                advanceTrackerCue(e);
                resetPatternLoopState(e);
            }
        }
    }
}
