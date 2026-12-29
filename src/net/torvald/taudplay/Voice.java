/*
 * One sounding voice (voice.js; taudplay-c's TaudVoice). A fresh Voice is
 * exactly what `new Voice()` leaves in the JavaScript.
 *
 * The C port embeds the chip and tract states in the voice (oplStore,
 * psgStore, formantStore, rigStore) and points `opl`/`psg`/`formant`/`fmRig`
 * at them; here the stores are allocated the first time they are wanted and
 * kept, so the "kept across notes" semantics are the same.
 *
 * Copyright (C) 2026 CuriousTorvald. Licensed under the GNU Lesser General
 * Public License version 3 or later — see COPYING.LESSER.
 */
package net.torvald.taudplay;

final class Voice {
    static final EnvPoint[] DEFAULT_ENV_3F = EnvPoint.make(0x3f);
    static final EnvPoint[] DEFAULT_ENV_80 = EnvPoint.make(0x80);

    static final class MemorySlots {
        int ef, g, huSpeed, huDepth, rSpeed, rDepth, ySpeed, yDepth;
        int d, i, j, jExt1, jExt2, o;
        double oExt;
        int q, tslide, w, k, l, n, p, z;
    }

    static final class ChannelState {
        double filterY1, filterY2, filterX1, filterX2;
        int bitcrusherCounter;
        double bitcrusherHeld;
        int nesDpcmCounter;

        void copyFrom(ChannelState o) {
            filterY1 = o.filterY1; filterY2 = o.filterY2; filterX1 = o.filterX1; filterX2 = o.filterX2;
            bitcrusherCounter = o.bitcrusherCounter; bitcrusherHeld = o.bitcrusherHeld; nesDpcmCounter = o.nesDpcmCounter;
        }

        void clear() {
            filterY1 = filterY2 = filterX1 = filterX2 = 0;
            bitcrusherCounter = 0; bitcrusherHeld = 0; nesDpcmCounter = 0;
        }
    }

    /** Renderer gains for a voice's (at most two) sample channels. */
    static final class SpatialCache {
        boolean valid;
        double az, el;
        int chans;
        int rendererGen;
        final double[] gains = new double[2 * 17];   /* 2 sample channels × SPATIAL_MAX_CHANNELS */
    }

    boolean active;
    int fader;
    double samplePos;
    double playbackRate = 1.0, currentPlaybackRate = 1.0;
    int pitchRampSamples;
    double pitchRampStep;
    double pitchRampTarget;     /* where the running glide heads (§8.8) */
    int pitchGlide;             /* what this tick's move is: PITCH_GLIDE_* */
    boolean pitchStepped;       /* the last tick had an arpeggio or a glissando */
    boolean portaUnderway;      /* the last G step left its target unreached */
    boolean portaQuick;         /* ... but had gone most of the way: a change of note (§8.8) */
    double fineSlideLag;        /* a fine slide's step not yet heard, note-word units (§8.8) */
    boolean snapPlaybackRate = true;
    boolean forward = true;
    int instrumentId;
    int displayInst;
    /** The LANE's instrument, what a note without a number plays: the last
     *  number on the lane, whatever stood beside it, a metainstrument's own and
     *  never its layer's. Lane state, the foreground voice's alone. */
    int laneInst;
    /** Which lane's own voice this is; −1 for a voice of the background pool. */
    int lane = -1;
    /* The layer a layered metainstrument resolved this voice's note to, or 0
     * (engine spec §12.4 Routing: the layer's chain, then the named one's). */
    int layerInst;
    /* Struck as a layer since the buses last ran: its route's LFOs restart. */
    boolean imixStruck;
    int sourceChannel = -1;
    int activePatchIndex = -1;

    boolean isLayerChild;
    double layerRelDetune;
    double layerFixedNote = -1;  /* −1 = not fixed; else the pitch, inside the cell's range */
    double layerRelPan, layerRelElevation;
    double layerMixGain = 1.0;
    double layerPitchMod;
    /* An effector's (Effector): the lane's voice as the silent key it plays
     * (never mixed); a note struck against the key, by its number (0: none) and
     * line, its volume as a part of the key's; what the effector's controls add
     * to the pan and the filter. */
    boolean fxKey;
    int fxLine, fxCut, fxRes;
    int fxSerial;
    double fxVol, fxPan;
    int nnaOverride = -1;
    boolean volEnvOn = true, panEnvOn = true, pitchEnvOn = true, filterEnvOn = true;
    boolean metaForeground;
    double metaForegroundDetune;
    boolean noteFading;

    FmRig fmRig;                /* null, or rigStore */
    FmRig rigStore;
    boolean fmOperator;
    Voice fmParent;

    /* OPL channel (item 209): null or oplStore, kept across notes. */
    OplState opl;
    OplState oplStore;
    boolean oplCarry;
    /* PSG pair (type 9): null or psgStore, kept across notes as OPL's is —
     * an oscillator's internal status lives here. */
    PsgState psg;
    PsgState psgStore;
    boolean psgCarry;
    /* Formant tract (item 212): null or formantStore. */
    FormantState formant;
    FormantState formantStore;
    /* A lyric instrument's place in its lyrics on this LANE: the syllable the
     * lane's next trigger of it sings. Read and written on the foreground
     * voice only. */
    int lyricPos;

    int noteVolume = 0x3f, channelVolume = 0x3f, rowVolume = 63;
    int channelPan = 0x80, rowPan = 32;
    boolean channelVolumeSet, channelPanSet;
    double notePan, noteElevation;

    double panAzimuth = 128.0, panElevation;
    double spatialTargetAz = 128.0, spatialTargetEl;
    boolean spatialSlideActive;
    final SpatialCache spatial = new SpatialCache();

    double currentMixVolume = 1.0;
    int volRampSamples;
    double volRampStep;
    double currentPan = 128.0;
    int panRampSamples;
    double panRampStep;
    boolean snapPan = true, snapMixVolume;

    boolean keyOff;
    int envIndex;
    double envTimeSec, envVolume = 1.0, envVolMix = 1.0, envVolStep;
    boolean hasVolEnv;          /* the ACTIVE volume envelope's P bit */
    int envPanIndex;
    double envPanTimeSec, envPan = 0.5;
    boolean hasPanEnv;
    boolean hasPitchEnv;
    int envPitchIndex;
    double envPitchTimeSec, envPitchValue = C.PITCH_ENV_REST;
    boolean hasFilterEnv;
    int envFilterIndex;
    double envFilterTimeSec, envFilterValue = 0.5;

    double fadeoutVolume = 1.0;
    /* fadeoutVolume as the mixer glides it across the tick (advanceFadeout). */
    double fadeoutMix = 1.0, fadeoutMixStep;
    /* The lane fader and the elevation as the mixer glides them
     * (Sampler.advanceFaderRamp / advanceElevRamp); NaN = snap next sample. */
    double faderCur = Double.NaN, faderStep; int faderAim, faderLeft;
    double elevCur = Double.NaN, elevAim, elevStep; int elevLeft;
    int rampOutSamples;
    double rampOutGain, rampOutStep;
    int attackRampSamples;
    int autoVibPhase;
    long autoVibTicksSinceTrigger;
    final Tables.SmoothRandom autoVibSmooth = new Tables.SmoothRandom();

    long activeSamplePtr;
    int activeSampleLength, activeSamplePlayStart, activeSampleLoopStart, activeSampleLoopEnd;
    int activeSamplingRate, activeLoopMode;
    /* The loop list the active sample plays (§8.2 "Loop lists"), or null: the
     * current loop's index (n = past the end), the repeats it has left, and
     * whether the list has seen the note's release. The active loop fields
     * above are the current loop's. */
    Loops.List loopList;
    int loopIdx, loopLeft;
    boolean loopReleased;
    double activeSampleDetune;
    /* How far the pitch this voice SOUNDS lies outside the sixteen octaves a
     * note value can hold: a layer or an operator whose detune (or fixed
     * note) takes it there keeps noteVal at the nearest end and carries the
     * rest here, into the playback rate (§9.18). 0 for any other voice. */
    double pitchExcess;
    int activeVibratoSpeed, activeVibratoSweep, activeVibratoDepth, activeVibratoRate;
    int activeVibratoWaveform;
    int activeChanCount = 1, activeChanMode;
    long activeChanPtr2;
    final ChannelState right = new ChannelState();

    EnvPoint[] activeVolEnv = DEFAULT_ENV_3F;
    int activeVolEnvLoop, activeVolEnvSustain;
    /* A node value's full volume: 63, or 255 for an instrument whose byte 14
     * bit 6 says its volume envelopes are 8-bit (resolveActiveEnvelopes). */
    int activeVolEnvMax = 63;
    EnvPoint[] activePanEnv = DEFAULT_ENV_80;
    int activePanEnvLoop, activePanEnvSustain;
    EnvPoint[] activePitchEnv = DEFAULT_ENV_80;
    int activePitchEnvLoop, activePitchEnvSustain;
    EnvPoint[] activeFilterEnv = DEFAULT_ENV_80;
    int activeFilterEnvLoop, activeFilterEnvSustain;
    boolean fadeWaits;          /* the instrument's fade-out waits for its volume envelope (Envelope.fading) */
    int activeFadeoutStep, activeDefaultCutoff = 0xff, activeDefaultResonance = 0xff;
    boolean filterSfMode;
    double activeAttenGain = 1.0;

    int nesDpcmCounter = 63;

    int currentCutoff = 0xff, currentResonance = 0xff;
    boolean filterActive;
    double filterA0 = 1.0, filterB0, filterB1, filterY1, filterY2;
    boolean filterIsBiquad;
    double filterBqB02, filterBqB1, filterBqA1, filterBqA2, filterX1, filterX2;
    int filterCutoffCached = -1, filterResonanceCached = -1;
    /* How many times a frame this voice's filter runs: an FM operator past
     * the first is filtered at its rack's rate, so its coefficients are made
     * for that rate. 0 or 1 = the engine's own. */
    int filterOversample;
    /* SoundFont-mode filter glide (Filter.advanceFilterGlide): cutoff in cents
     * and Q where they stand, per-sample steps, samples left, the refresh's
     * targets. sfCents NaN = the next refresh lands at once. */
    double sfCents = Double.NaN, sfCentsIncr, sfHzAim, sfQ, sfQIncr, sfQAim;
    int sfCentsLeft, sfCentsAim, sfQLeft;

    int randomVolBias, randomPanBias;
    double pitchPanBias;        /* pitch-pan separation's offset for this note (§4.3) */

    double noteVal, basePitch = 0x4000;  /* 4096-TET; a wide cell's note carries sixteenths */
    /** The pitch the note was struck at, wherever slides have taken it since: its
     *  KEY. An instrument number that strikes nothing finds the note's patch by it
     *  (Row.rebindPatch), so a bent note keeps its sample. */
    double struckNote;
    double amigaPeriod = -1.0, linearFreq = -1.0;
    double renderPitch;
    double pitchModDelta;

    int rowEffect, rowEffectArg;
    int slideMode, slideArg;    /* E (1), F (2), coarse; 0 = none */
    int volSlide;               /* D, coarse: steps a tick */
    double tonePortaTarget = -1;
    int tonePortaSpeed;
    int arpOff1, arpOff2;
    boolean arpActive;
    int lastArpVoice;
    int tremorOn, tremorOnTime = 1, tremorOffTime = 1;
    boolean tremorPhaseOn = true;
    int tremorTickInPhase;

    boolean vibratoActive;
    int vibratoLfoPos, vibratoWave;
    final Tables.SmoothRandom vibratoSmooth = new Tables.SmoothRandom();
    boolean vibratoRetrig = true;
    int vibratoFineShift = 6;
    boolean vibratoWide;        /* S $3x's bit 6: four times as far */
    boolean tremoloActive;
    int tremoloLfoPos, tremoloWave;
    final Tables.SmoothRandom tremoloSmooth = new Tables.SmoothRandom();
    boolean tremoloRetrig = true;
    boolean panbrelloActive;
    int panbrelloLfoPos, panbrelloWave;
    final Tables.SmoothRandom panbrelloSmooth = new Tables.SmoothRandom();
    boolean panbrelloRetrig = true;
    int panbrelloOffset;
    boolean glissandoOn;

    int retrigCounter, retrigInterval, retrigVolMod;   /* the counter counts DOWN */
    boolean retrigActive;
    boolean retrigLoad;     /* a note on this tick: it loads the counter and does not count */
    /* Z $DFFF on this row: its note is struck on top of the one that sounds —
     * envelopes, key-off and fade go on (Trigger.triggerNoteSeed). */
    boolean strikeKeeps;
    /* Z $D111 stands on the lane (Z $D110 takes it back): an instrument number
     * that strikes nothing waits for the end of the sample's loop. takeInst is
     * the instrument that waits (0 = none), takeNote the note its patch is
     * picked by, the row's (−1 = the one that was struck). */
    boolean takesAtLoop;
    int takeInst;
    double takeNote;
    /* What each envelope gave the tick before this one, at rest for a note
     * just struck: where S $77…$7D stop it (Effects.envRun), since the value
     * of this tick is made as the last one ends. While stopped, the value it
     * goes on with. */
    double envVolWas, envPanWas, envPitchWas, envFilterWas;
    /* The voice ended because its sample did, not by a cut, a fade or its
     * envelope: Q strikes it again. noteSerial numbers the lane's struck
     * notes; partOfNote is that number on the note's layers and operators
     * (0 = none), which stay in the pool for it once out of sample. */
    boolean ranOut;
    int noteSerial, partOfNote;
    /* Set by retrigHandOff on a voice Q just ghosted; read and cleared by the
     * restart, whose chip then keys on from silence. */
    boolean retrigFresh;

    /* S $Dx: the row's cell, whole, played on tick noteDelayTick (−1 = none) as
     * if the row began there. cellTick is the tick the lane's cell did begin
     * on: that is its first tick, on which no slide moves yet. */
    int noteDelayTick = -1;
    Cell delayedCell;           /* made the first time the lane has one */
    int cellTick;
    int keyOffTick = -1;        /* a key-off held back by `^` (−1 = none) */
    int noteActionTick = -1, delayedAction = -1;
    int cutAtTick = -1;
    boolean noteWasCut;

    /* Release trigger (file format §9.22, engine spec §5.10): set on the voice
     * a LANE's note was struck on when its instrument has a release
     * instrument, carried by the ghost that takes the note over, cleared once
     * the release has sounded (Release.fire) or will never sound. relNote is
     * the note as struck, relBase the voice's noteVal just after (a layer 0's
     * or an operator 0's own pitch), so the release follows a slide; relVol
     * the volume it was struck at; relHeld the seconds it has been held,
     * counted per tick. */
    boolean relArmed;
    int relInst, relFlags, relDecay, relVol;
    double relNote, relBase, relHeld;
    /* A RELEASE voice that follows its lane's pitch commands (E, F, G, L)
     * until the lane strikes a new note: one fired from the lane's own note.
     * relFollowOffset is its pitch against that note (a layer's place). */
    boolean relFollow;
    double relFollowOffset;

    /* Lane controllers (Control, engine spec §5.11). On a LANE's voice: the
     * controllers as its commands left them (UNSET: never set), and the row's
     * `^` — the ticks its key-off waits and its release velocity (−1 for
     * none). */
    final int[] laneCtl = new int[Control.SOURCES];
    int keyOffDelay = -1, rowRelVel = -1;
    /* On any voice: a key-off the sustain pedal holds (and whether it lifts
     * the sustain whatever the instrument says), the velocity it was let go at
     * (−1 none), the pitch and volume it was struck at (what an `IMod` item's
     * range is read against) and what the controllers make of it. */
    boolean pedalHeld, pedalForce;
    int relVel = -1;
    double ctlNote;
    int ctlVol;
    boolean ctlOn;              /* the instrument has routes: the values below count */
    double ctlPitch, ctlVibrato, ctlVibratoHz, ctlGain = 1.0, ctlPan;
    int ctlCutoff, ctlResonance;

    int invertSpeed, invertAccumulator, invertWritePos;
    boolean invertOnRow;        /* S $F0xx stands on this row */

    int funkSpeed, funkMode, funkAccumulator;
    boolean funkOnRow;          /* Z $Ffxx stands on this row */
    int funkWalk = -1, funkPos = -1, funkWindow = -1;
    int funkXfade, funkXfadeLen = 1, funkXfadeOffset;

    int modPeriod, modTickCount, modWritePos, modXfade;
    boolean modExtended;
    double modStepTicks, modSamplesIntoStep;
    final ModGeom modGeom = new ModGeom();
    int modFunkWindow = -1, modFunkXfade, modFunkXfadeLen = 1, modFunkXfadeOffset;

    int loopStartRow, loopCount;
    boolean dittoActive;
    int dittoSourceStart, dittoLength, dittoEndRow;

    int tempoSlideDir, tempoSlideAmount;
    int wSlideDir, wSlideAmount;
    int volColSlideUp, volColSlideDown;
    int panColSlideRight, panColSlideLeft, chanPanSlideRight, chanPanSlideLeft;
    int nSlideDir;

    int clipMode, bitcrusherDepth, bitcrusherSkip, bitcrusherCounter;
    double bitcrusherHeld;
    int overdriveAmp;

    final MemorySlots mem = new MemorySlots();

    double panLawPan = Double.NaN, panLawL, panLawR;

    /* The harmonic filter's state (Imix, engine spec §12.4 `harm`), made the
     * first time the voice passes through one. `harmOuter` is the second
     * one's, where a layer's chain and the named instrument's both filter
     * (§12.4 Routing): the named one's, after the layer's. */
    Imix.HarmVoice harm, harmOuter;

    Voice() {
        java.util.Arrays.fill(laneCtl, Control.UNSET);
        right.nesDpcmCounter = 63;
        modGeom.epoch = -1;
        modGeom.base = -1;
        modGeom.len = -1;
    }

    /** The lane this voice sounds for: a lane's voice is its own, a ghost names
     *  the lane that spawned it. */
    int laneOf() { return lane >= 0 ? lane : sourceChannel; }

    /* The stores, allocated on first use (the C embeds them). */
    OplState oplStore() { if (oplStore == null) oplStore = new OplState(); return oplStore; }
    PsgState psgStore() { if (psgStore == null) psgStore = new PsgState(); return psgStore; }
    FormantState formantStore() { if (formantStore == null) formantStore = new FormantState(); return formantStore; }
    FmRig rigStore() { if (rigStore == null) rigStore = new FmRig(); return rigStore; }
}
