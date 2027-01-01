/*
 * One Ixmp patch of an instrument's keyboard map (inst.js; TaudPatch).
 *
 * Copyright (C) 2026 CuriousTorvald. Licensed under the GNU Lesser General
 * Public License version 3 or later — see COPYING.LESSER.
 */
package net.torvald.taudplay;

final class Patch {
    /** Its place in the instrument's list (the C's pointer difference). */
    int index;
    int pitchStart, pitchEnd, volumeStart, volumeEnd;
    /* The pitch extension (§9.18, PitchExt): what the instrument's `IPit`
     * entry adds to the three 16-bit pitch fields, in 4096-TET units; 0
     * without one. dHi is added to the EXCLUSIVE end of the range, pitchEnd + 1. */
    double dLo, dHi, dDetune;
    /* The volume range below its six bits, as PitchExt.volInRange reads it: 0
     * is the whole of the step the field names (§9.11, the record's `W` flag). */
    int vLo, vHi;
    long samplePtr;
    int sampleLength, playStart, loopStart, loopEnd, samplingRate, sampleDetune;
    int loopMode, defaultPan = 0xff, defaultNoteVolume;
    int vibratoSpeed, vibratoSweep, vibratoDepth, vibratoRate, vibratoWaveform = 0xff;
    boolean hasVolEnv, hasPanEnv, hasFilterEnv, hasPitchEnv;
    final EnvPoint[] volEnv = EnvPoint.make(0), panEnv = EnvPoint.make(0);
    final EnvPoint[] filterEnv = EnvPoint.make(0), pitchEnv = EnvPoint.make(0);
    int volEnvLoop, volEnvSustain, panEnvLoop, panEnvSustain;
    int filterEnvLoop, filterEnvSustain, pitchEnvLoop, pitchEnvSustain;
    boolean hasExtra;
    int fadeoutStep;
    boolean filterSfMode;
    int extraCutoff = 0xff, extraResonance = 0xff, extraInitialAttenOctet;
    boolean hasChanBlock;
    int chanCount = 1, chanMode = C.CHAN_MODE_DISCRETE, chanFlags, chanPtrCount;
    final long[] chanPtrs = new long[15];
    /* Version byte bit 6 (§9.11): a FALLBACK patch, which a trigger reaches
     * only when no ordinary patch contains it. */
    boolean fallback;
    /* Whose turn it is among the alternatives this patch heads (§9.11 "Round
     * robin and random"): kept by the FIRST of a trigger's alternatives.
     * Engine state, not file data: Inst.resetPatchTurns sets it. A uint32_t
     * in the C, so a long here. */
    long turn;
    /** The `ILup` entry whose guard matches this patch (Loops), or null. */
    Loops.List loops;

    boolean isStereo() { return hasChanBlock && chanCount == 2 && chanPtrCount >= 1; }

    boolean vibratoInherits() {
        return vibratoWaveform == 0xff && vibratoSpeed == 0 &&
            vibratoSweep == 0 && vibratoDepth == 0 && vibratoRate == 0;
    }
}
