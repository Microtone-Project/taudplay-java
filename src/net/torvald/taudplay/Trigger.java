/*
 * Trigger path + NNA/Metainstrument machinery — port of trigger.js
 * (taudplay-c trigger.c).
 *
 * Copyright (C) 2026 CuriousTorvald. Licensed under the GNU Lesser General
 * Public License version 3 or later — see COPYING.LESSER.
 */
package net.torvald.taudplay;

import static net.torvald.taudplay.C.*;

final class Trigger {
    private Trigger() {}

    /** What the INSTRUMENT left on the note-pan axis for the trigger just
     *  run: [notePan, noteElevation, present]. Read only by
     *  triggerMetaOrNote. */
    static final class NotePanSeed { double pan, elevation; boolean present; }

    private static void resolveActiveEnvelopes(Voice v, Inst inst, Patch patch) {
        EnvPoint[] pitEnv = inst.pfEnvelopes, filEnv = inst.pfEnvelopes;
        int pitLoop = 0, pitSus = 0, filLoop = 0, filSus = 0;
        boolean pitOn = false, filOn = false;

        if (patch != null && patch.hasVolEnv) {
            v.activeVolEnv = patch.volEnv;
            v.activeVolEnvLoop = patch.volEnvLoop;
            v.activeVolEnvSustain = patch.volEnvSustain;
        } else {
            v.activeVolEnv = inst.volEnvelopes;
            v.activeVolEnvLoop = inst.volEnvLoop;
            v.activeVolEnvSustain = inst.volEnvSustainWord;
        }
        /* An Ixmp patch's volume envelope is in its instrument's units: byte
         * 14's bit 6 says whether a node's full volume is 63 or 255 (file
         * format §7.2). */
        v.activeVolEnvMax = inst.volEnv8() ? 255 : 63;
        /* The volume envelope answers to its P bit like every other envelope
         * (spec §7.2): a record that says "absent" plays at unity whatever its
         * nodes hold. */
        v.hasVolEnv = Envelope.envPresent(v.activeVolEnvLoop);
        if (patch != null && patch.hasPanEnv) {
            v.activePanEnv = patch.panEnv;
            v.activePanEnvLoop = patch.panEnvLoop;
            v.activePanEnvSustain = patch.panEnvSustain;
        } else {
            v.activePanEnv = inst.panEnvelopes;
            v.activePanEnvLoop = inst.panEnvLoop;
            v.activePanEnvSustain = inst.panEnvSustainWord;
        }

        if (Envelope.envPresent(inst.pfEnvLoop)) {
            if (((inst.pfEnvLoop >> 7) & 1) != 0) {
                filEnv = inst.pfEnvelopes; filLoop = inst.pfEnvLoop; filSus = inst.pfEnvSustainWord; filOn = true;
            } else {
                pitEnv = inst.pfEnvelopes; pitLoop = inst.pfEnvLoop; pitSus = inst.pfEnvSustainWord; pitOn = true;
            }
        }
        if (Envelope.envPresent(inst.pf2EnvLoop)) {
            if (((inst.pf2EnvLoop >> 7) & 1) != 0) {
                filEnv = inst.pf2Envelopes; filLoop = inst.pf2EnvLoop; filSus = inst.pf2EnvSustainWord; filOn = true;
            } else {
                pitEnv = inst.pf2Envelopes; pitLoop = inst.pf2EnvLoop; pitSus = inst.pf2EnvSustainWord; pitOn = true;
            }
        }
        if (patch != null && patch.hasPitchEnv) {
            pitEnv = patch.pitchEnv; pitLoop = patch.pitchEnvLoop; pitSus = patch.pitchEnvSustain;
            pitOn = Envelope.envPresent(patch.pitchEnvLoop);
        }
        if (patch != null && patch.hasFilterEnv) {
            filEnv = patch.filterEnv; filLoop = patch.filterEnvLoop; filSus = patch.filterEnvSustain;
            filOn = Envelope.envPresent(patch.filterEnvLoop);
        }
        v.activePitchEnv = pitEnv; v.activePitchEnvLoop = pitLoop;
        v.activePitchEnvSustain = pitSus; v.hasPitchEnv = pitOn;
        v.activeFilterEnv = filEnv; v.activeFilterEnvLoop = filLoop;
        v.activeFilterEnvSustain = filSus; v.hasFilterEnv = filOn;

        if (patch != null && patch.hasExtra) {
            v.activeFadeoutStep = patch.fadeoutStep;
            v.filterSfMode = patch.filterSfMode;
            v.activeDefaultCutoff = patch.extraCutoff;
            v.activeDefaultResonance = patch.extraResonance;
            v.activeAttenGain = Tables.attenGainOf(patch.extraInitialAttenOctet);
        } else {
            v.activeFadeoutStep = inst.volumeFadeoutLow | ((inst.fadeoutHigh & 0x0f) << 8);
            v.filterSfMode = inst.filterSfMode();
            v.activeDefaultCutoff = inst.defaultCutoff16();
            v.activeDefaultResonance = inst.defaultResonance16();
            v.activeAttenGain = Tables.attenGainOf(inst.initialAttenOctet);
        }
        v.fadeWaits = inst.fadeWaits();
    }

    static void applyActiveSample(Voice v, Inst inst, Patch patch) {
        v.activePatchIndex = patch == null || inst.extraPatches == null ? -1 : patch.index;
        if (patch == null) {
            v.activeSamplePtr = inst.samplePtr;
            v.activeSampleLength = inst.sampleLength;
            v.activeSamplePlayStart = inst.samplePlayStart;
            v.activeSampleLoopStart = inst.sampleLoopStart;
            v.activeSampleLoopEnd = inst.sampleLoopEnd;
            /* An OPL or PSG instrument's rate is its C2SPD; 0 plays at the
             * tracker convention (§7.8, §7.9) — the pitch has to come from
             * somewhere. */
            v.activeSamplingRate = inst.isChip() && inst.samplingRate == 0 ? OPL_C4_RATE : inst.samplingRate;
            v.activeSampleDetune = inst.sampleDetuneSigned() + inst.dSampleDetune;
            v.activeLoopMode = inst.loopMode;
            v.activeVibratoSpeed = inst.vibratoSpeed;
            v.activeVibratoSweep = inst.vibratoSweep;
            v.activeVibratoDepth = inst.vibratoDepth;
            v.activeVibratoRate = inst.vibratoRate;
            v.activeVibratoWaveform = inst.vibratoWaveform();
            v.activeChanCount = 1;
            v.activeChanMode = 0;
            v.activeChanPtr2 = 0;
        } else {
            boolean vibDefer = patch.vibratoInherits();
            v.activeSamplePtr = patch.samplePtr;
            v.activeSampleLength = patch.sampleLength;
            v.activeSamplePlayStart = patch.playStart;
            v.activeSampleLoopStart = patch.loopStart;
            v.activeSampleLoopEnd = patch.loopEnd;
            v.activeSamplingRate = patch.samplingRate;
            v.activeSampleDetune = patch.sampleDetune + patch.dDetune;
            v.activeLoopMode = patch.loopMode;
            v.activeVibratoSpeed = vibDefer ? inst.vibratoSpeed : patch.vibratoSpeed;
            v.activeVibratoSweep = vibDefer ? inst.vibratoSweep : patch.vibratoSweep;
            v.activeVibratoDepth = vibDefer ? inst.vibratoDepth : patch.vibratoDepth;
            v.activeVibratoRate = vibDefer ? inst.vibratoRate : patch.vibratoRate;
            v.activeVibratoWaveform = patch.vibratoWaveform == 0xff ? inst.vibratoWaveform() : patch.vibratoWaveform & 0x0f;
            if (patch.isStereo()) {
                v.activeChanCount = 2;
                v.activeChanMode = patch.chanMode;
                v.activeChanPtr2 = patch.chanPtrs[0];
            } else {
                v.activeChanCount = 1;
                v.activeChanMode = 0;
                v.activeChanPtr2 = 0;
            }
        }
        /* A loop list (§8.2 "Loop lists") stands in for the sample's length,
         * play start and loop; a one-shot keeps being one, taking only the
         * length and play start. The caller settles the list (Loops.start)
         * once the playhead and the key-off stand. */
        v.loopList = patch != null ? patch.loops : inst.loops;
        if (v.loopList != null) {
            v.activeSampleLength = v.loopList.length;
            v.activeSamplePlayStart = v.loopList.playStart;
            if ((v.activeLoopMode & 3) == 3) v.loopList = null;
        }
        resolveActiveEnvelopes(v, inst, patch);
    }

    static int rowVolumeFromDefault(Inst inst, Patch patch, int volMax) {
        int dnv = patch != null && patch.defaultNoteVolume != 0 ? patch.defaultNoteVolume : inst.defaultNoteVolume;
        if (dnv == 0) return volMax;
        return volMax == 0xff ? dnv : (dnv * 63 + 127) / 255;
    }

    /** Drop bg[idx] on the spot — and, for a ghosted rack, its operands too. */
    private static void dropBackgroundVoice(Engine e, int idx) {
        Voice culled = e.bg[idx];
        culled.active = false;
        culled.relArmed = false;
        e.bgRemoveAt(idx);
        if (culled.fmRig != null) {
            for (int i = e.bgCount - 1; i >= 0; i--) {
                Voice bg = e.bg[i];
                if (!bg.fmOperator || bg.fmParent != culled) continue;
                bg.active = false;
                bg.fmOperator = false;
                bg.fmParent = null;
                bg.isLayerChild = false;
                e.bgRemoveAt(i);
            }
        }
    }

    /** Already on its way out: no longer counts towards the cap. */
    private static boolean bgLeaving(Voice v) {
        return !v.active || v.rampOutSamples > 0 ||
            (v.fmOperator && v.fmParent != null && v.fmParent.rampOutSamples > 0);
    }

    /** Cap the pool at MAX_BG_VOICES sounding NOTES (the player keeps the
     *  engine's default polyphony limit): a ghost, a layer child — and an FM
     *  rack, which is one note however many operators it has. An operator is
     *  an operand of the note it shapes, not a note (spec §5.5.1, "Cost"): it
     *  does not count, and it goes when its rack goes. The evicted voice is
     *  ramped out, not dropped; a hard drop only past twice the cap. */
    static void capBackgroundVoices(Engine e) {
        int live = 0, held = 0;
        if (e.releaseCapHold) { e.releaseCapDue = true; return; }
        for (int i = 0; i < e.bgCount; i++) {
            if (e.bg[i].fmOperator || Spatial.isParked(e, e.bg[i])) continue;
            held++;
            if (!bgLeaving(e.bg[i])) live++;
        }
        while (live > MAX_BG_VOICES) {
            int idx = -1;
            for (int i = 0; i < e.bgCount; i++) {
                Voice v = e.bg[i];
                if (!bgLeaving(v) && !v.isLayerChild && !v.fmOperator) { idx = i; break; }
            }
            if (idx < 0) for (int i = 0; i < e.bgCount; i++) if (!bgLeaving(e.bg[i]) && !e.bg[i].fmOperator) { idx = i; break; }
            /* A ghosted rack's operands follow its carrier's ramp (bgLeaving).
             * The limit taking a note is not its release (§9.22). */
            e.bg[idx].relArmed = false;
            Sampler.startCutRamp(e, e.bg[idx]);
            live--;
        }
        while (held > 2 * MAX_BG_VOICES) {
            int idx = -1;
            for (int i = 0; i < e.bgCount; i++) if (!e.bg[i].isLayerChild && !e.bg[i].fmOperator && !Spatial.isParked(e, e.bg[i])) { idx = i; break; }
            if (idx < 0) for (int i = 0; i < e.bgCount; i++) if (!e.bg[i].fmOperator && !Spatial.isParked(e, e.bg[i])) { idx = i; break; }
            dropBackgroundVoice(e, idx);
            held--;
        }
    }

    private static void releaseLayerChildren(Engine e, int vi) {
        int override = e.voices[vi].nnaOverride;
        for (int i = 0; i < e.bgCount; i++) {
            Voice bg = e.bg[i];
            if (!bg.isLayerChild || bg.sourceChannel != vi) continue;
            if (bg.fmOperator) continue;
            bg.isLayerChild = false;
            bg.partOfNote = 0;
            bg.layerPitchMod = 0;
            int nna = override >= 0 ? override : e.instruments[bg.instrumentId].newNoteAction();
            switch (nna) {
            case 0:
            case 4:
                if (!bg.keyOff) Envelope.keyOff(e, bg, false);
                break;
            case 1: Sampler.startCutRamp(e, bg); break; /* ramped out, as layer 0's ghost is */
            case 3: bg.noteFading = true; break;
            default: break;
            }
        }
    }

    static void cutLayerChildren(Engine e, int vi) {
        for (int i = 0; i < e.bgCount; i++) {
            if (Spatial.isSoundingChild(e, e.bg[i], vi)) Sampler.startCutRamp(e, e.bg[i]);
        }
    }

    private static double pitchOf(Meta.Layer l, double noteVal) { return l.pitch(noteVal); }

    private static void seedChildLaneContext(Voice child, Voice voice, int chanPan, int chanRowPan,
                                             int chanPanbrello, double chanAzimuth, double chanElevation) {
        child.channelVolume = voice.channelVolume;
        child.channelVolumeSet = voice.channelVolumeSet;
        child.channelPanSet = voice.channelPanSet;
        child.channelPan = chanPan;
        child.rowPan = chanRowPan;
        child.panbrelloOffset = chanPanbrello;
        child.panAzimuth = chanAzimuth;
        child.panElevation = chanElevation;
        child.clipMode = voice.clipMode;
        child.bitcrusherDepth = voice.bitcrusherDepth;
        child.bitcrusherSkip = voice.bitcrusherSkip;
        child.overdriveAmp = voice.overdriveAmp;
    }

    private static boolean fmSounds(Engine e, Meta.Layer o, double noteVal, int seedVol) {
        /* An operator is an ordinary instrument or a low meta (an OPL channel
         * or a PSG pair, read as the chip reads its carriers). A high meta is
         * not: a formant instrument, a layer table or another rack is a sound
         * made OUT of sources, and taking one would be recursion (§7.4). */
        return o.instIdx >= 1 && o.instIdx <= 1023 &&
            !e.instruments[o.instIdx].isMeta() && !e.instruments[o.instIdx].isHighMeta() &&
            PitchExt.pitchInRange(noteVal, o.pitchStart, o.dLo, o.pitchEnd, o.dHi) &&
            PitchExt.volInRange(seedVol, o.volStart, o.vLo, o.volEnd, o.vHi);
    }

    /* The syllable a trigger of a LYRIC INSTRUMENT sings on the lane whose
     * foreground voice is `voice` (spec §5.5.3, "Lyric instruments"), or null
     * for any other instrument. An instrument byte starts the lyrics over;
     * every trigger sings the syllable at the lane's position and moves it
     * on, back to the first after the last.
     *
     * A tone portamento (G, L) that triggers only because nothing is
     * sounding on the lane — a play started after the note it glides, or a
     * note that had run out — is still that note's glide (`glide`): it says
     * the syllable the lane's note was singing again and leaves the position
     * where it is, as a glide from a sounding note does. An instrument byte
     * still starts the lyrics over, handing the note its first syllable when
     * it was singing none of this instrument's (the porta row's instrument
     * change, Row.applyInstrumentChange). */
    private static FormantPatch lyricTrigger(Voice voice, Inst inst, int instId, boolean glide) {
        if (inst.lyric == null) return null;
        int n = inst.lyricEntry.numSyllables;
        if (glide) {
            FormantPatch cur = voice.formant != null ? voice.formant.patch : null;
            int k = -1;
            /* JS inst.lyric.indexOf(cur): the syllable patches are this array. */
            if (cur != null) for (int i = 0; i < n; i++) if (inst.lyric[i] == cur) { k = i; break; }
            if (instId != 0) {
                voice.lyricPos = 0;
                return k >= 0 ? cur : inst.lyric[0];
            }
            if (k >= 0) return cur;
        }
        if (instId != 0 || voice.lyricPos >= n) voice.lyricPos = 0;
        FormantPatch syl = inst.lyric[voice.lyricPos];
        voice.lyricPos = voice.lyricPos + 1 >= n ? 0 : voice.lyricPos + 1;
        return syl;
    }

    /** A lane's note: a note still armed on the voice is let go by it — the
     *  implicit release of a new note on the lane (§9.22) — the releases still
     *  following the lane are left to ring where they are, and the new note is
     *  armed with its own instrument's release, if any. A GLIDE with no
     *  instrument byte (a G or L that starts a silent lane again: a lyric
     *  syllable's) strikes nothing: no release is fired or armed, and what
     *  follows the lane goes on following. With an instrument byte it is a
     *  strike. */
    static void triggerMetaOrNote(Engine e, Voice voice, int vi, double noteVal, int instId, int rowVolOverride,
                                  boolean glide) {
        int noteInst = instId != 0 ? instId : voice.laneInst;
        if (e.fx != null && !(glide && instId == 0)) e.fx.restruck(e, vi);
        if (glide && instId == 0) {
            triggerMetaOrNote0(e, voice, vi, noteVal, instId, rowVolOverride, glide);
            Release.followGlide(e, vi, noteVal);
            return;
        }
        if (voice.relArmed) Release.fire(e, voice);
        triggerMetaOrNote0(e, voice, vi, noteVal, instId, rowVolOverride, glide);
        Release.unfollow(e, vi);
        /* A strike that keeps a note let go (Z $DFFF) has been let go already. */
        if (!(voice.keyOff || voice.noteFading)) Release.arm(e, voice, noteInst, noteVal);
    }

    /** The layers of a note that the lane's controllers let sound (Control), in
     *  place: the first of them is the note's layer 0. */
    private static int layersSounding(Engine e, int vi, Meta.Layer[] layers, int n, double noteVal, int seedVol, int relVel) {
        int m = 0;
        for (int k = 0; k < n; k++) {
            Meta.Layer l = layers[k];
            if (Control.sounds(e, vi, l.instIdx, pitchOf(l, noteVal), seedVol, relVel)) layers[m++] = l;
        }
        return m;
    }

    /** A voice of a layered metainstrument's note: it sounds layer `layer`,
     *  whose chain it passes through before the named instrument's (engine spec
     *  §12.4 Routing), and that route's LFOs restart for it when the buses next
     *  run. */
    private static void strikeLayer(Engine e, Voice v, int layer) {
        v.layerInst = layer;
        if (!v.imixStruck) { v.imixStruck = true; e.imixStruckPending++; }
    }

    /** Strike the first entry of a table — layer 0, operator 0 — on the lane's own
     *  voice. `bare`: the note named no instrument, and what a number would bring
     *  stays the lane's (§5.2): its note pan, and the invert loop's place. */
    private static void strikeFirst(Engine e, Voice voice, Meta.Layer entry, double noteVal,
                                    int rowVolOverride, boolean bare, NotePanSeed seed) {
        double pan = voice.notePan;
        double elevation = voice.noteElevation;
        int invertPos = voice.invertWritePos;
        triggerNoteSeed(e, voice, pitchOf(entry, noteVal), entry.instIdx, rowVolOverride, seed, null);
        if (!bare) return;
        voice.notePan = pan;
        voice.noteElevation = elevation;
        voice.invertWritePos = invertPos;
    }

    /** glide: a G/L on a silent lane, triggering as its note's glide (lyrics).
     *  `instId` 0: a note without a number, which plays the lane's instrument. */
    private static void triggerMetaOrNote0(Engine e, Voice voice, int vi, double noteVal, int instId, int rowVolOverride,
                                           boolean glide) {
        Meta.Layer[] layers = new Meta.Layer[META_MAX_LAYERS];
        NotePanSeed seed = new NotePanSeed();
        boolean bare = instId == 0;

        if (!bare) voice.laneInst = instId;
        voice.displayInst = voice.laneInst;
        /* A note on an instrument with a mixing chain (item 217): its bus
         * restarts the LFOs that retrigger on a note, at the top of the span
         * this lands in. */
        e.imixTrig[voice.displayInst & 0x3ff] = true;
        releaseLayerChildren(e, vi);
        Fm.dropFmOperators(e, vi);
        voice.ranOut = false;
        voice.panbrelloOffset = 0;      /* what a Y left (Tick) was the last note's */
        voice.noteSerial = ++e.noteSerial;
        Inst inst = e.instruments[voice.laneInst];
        if (!inst.isMeta()) {
            if (bare) voice.instrumentId = voice.laneInst;      /* one still waiting (Z $D111), too */
            triggerNote(e, voice, noteVal, instId, rowVolOverride, lyricTrigger(voice, inst, instId, glide));
            voice.layerMixGain = 1.0;
            voice.layerRelDetune = 0;
            voice.layerFixedNote = -1;
            voice.layerRelPan = 0;
            voice.layerRelElevation = 0;
            voice.isLayerChild = false;
            return;
        }
        /* The lane has one note volume, whatever its layers: without a number it
         * stays, and picks the layers as a volume written out would. */
        if (bare && rowVolOverride < 0) rowVolOverride = voice.noteVolume;
        int seedVol = rowVolOverride >= 0 ? zoneVol(e, rowVolOverride) : ZONE_VOL_MAX;
        if (inst.isFm()) {
            triggerFmRack(e, voice, vi, noteVal, inst, rowVolOverride, seedVol, bare);
            return;
        }
        /* A table of a kind this engine does not know sounds nothing (§7.4):
         * its entries have the Layered shape, but what they mean is the kind's. */
        if (inst.meta.type != META_TYPE_LAYERED) {
            voice.active = false;
            voice.layerMixGain = 1.0;
            voice.layerRelDetune = 0;
            voice.layerFixedNote = -1;
            return;
        }
        int nLayers = resolveLayers(e, inst, noteVal, seedVol, layers);
        nLayers = layersSounding(e, vi, layers, nLayers, noteVal, seedVol, -1);
        if (nLayers == 0) {
            voice.active = false;
            voice.layerMixGain = 1.0;
            voice.layerRelDetune = 0;
            voice.layerFixedNote = -1;
            return;
        }
        Meta.Layer l0 = layers[0];
        int chanPan = voice.channelPan, chanRowPan = voice.rowPan;
        double chanAzimuth = voice.panAzimuth, chanElevation = voice.panElevation;
        strikeFirst(e, voice, l0, noteVal, rowVolOverride, bare, seed);
        boolean l0HasPan = seed.present;
        double l0Pan = l0HasPan ? seed.pan : 0;
        double l0Elevation = l0HasPan ? seed.elevation : 0;
        voice.layerMixGain = Tables.META_MIX_GAIN[l0.mixOctet & 0xff];
        voice.layerRelDetune = 0;
        voice.layerFixedNote = l0.fixedPitch ? pitchOf(l0, noteVal) : -1;
        voice.pitchExcess = l0.excess(noteVal);
        voice.layerRelPan = 0;
        voice.layerRelElevation = 0;
        voice.isLayerChild = false;
        voice.metaForeground = true;
        voice.metaForegroundDetune = l0.detune + l0.dDetune;
        strikeLayer(e, voice, l0.instIdx);
        for (int k = 1; k < nLayers; k++) {
            Meta.Layer lk = layers[k];
            Voice child = new Voice();
            seedChildLaneContext(child, voice, chanPan, chanRowPan, voice.panbrelloOffset, chanAzimuth, chanElevation);
            child.sourceChannel = vi;       /* first: it is struck under the lane's controllers */
            triggerNoteSeed(e, child, pitchOf(lk, noteVal), lk.instIdx, rowVolOverride, seed, null);
            child.isLayerChild = true;
            child.partOfNote = voice.noteSerial;
            child.displayInst = voice.displayInst;
            strikeLayer(e, child, lk.instIdx);
            child.layerRelDetune = lk.note(noteVal) - l0.note(noteVal);
            child.layerFixedNote = lk.fixedPitch ? pitchOf(lk, noteVal) : -1;
            child.pitchExcess = lk.excess(noteVal);
            if (seed.present) {
                child.layerRelPan = seed.pan - l0Pan;
                child.layerRelElevation = seed.elevation - l0Elevation;
            } else {
                child.layerRelPan = 0;
                child.layerRelElevation = 0;
            }
            child.notePan = Spatial.boundNotePan(e, voice.notePan + child.layerRelPan);
            child.noteElevation = voice.noteElevation + child.layerRelElevation;
            child.layerMixGain = Tables.META_MIX_GAIN[lk.mixOctet & 0xff];
            e.bgPush(child);
        }
        capBackgroundVoices(e);
    }

    private static void triggerFmRack(Engine e, Voice voice, int vi, double noteVal, Inst inst,
                                      int rowVolOverride, int seedVol, boolean bare) {
        Meta meta = inst.meta;
        Meta.Layer[] ops = meta.layers;
        boolean[] referenced = new boolean[FM_MAX_OPERATORS];

        if (!meta.hasProgram || !fmSounds(e, ops[0], noteVal, seedVol)) {
            voice.active = false;
            voice.fmRig = null;
            voice.layerMixGain = 1.0;
            voice.layerRelDetune = 0;
            voice.layerFixedNote = -1;
            return;
        }
        Fm.referencedOperators(meta.program, meta.programLen, meta.count, referenced);

        int chanPan = voice.channelPan, chanRowPan = voice.rowPan;
        double chanAzimuth = voice.panAzimuth, chanElevation = voice.panElevation;
        /* What each operator SOUNDS: the trigger at its ratio, or a FIXED-
         * frequency operator's own note (item 278, the DX7's FIXED mode). */
        strikeFirst(e, voice, ops[0], noteVal, rowVolOverride, bare, new NotePanSeed());
        voice.layerMixGain = 1.0;
        voice.layerRelDetune = 0;
        voice.layerFixedNote = ops[0].fixedPitch ? pitchOf(ops[0], noteVal) : -1;
        voice.pitchExcess = ops[0].excess(noteVal);
        voice.layerRelPan = 0;
        voice.layerRelElevation = 0;
        voice.isLayerChild = false;
        voice.metaForeground = true;
        voice.metaForegroundDetune = ops[0].detune + ops[0].dDetune;

        /* The rig is built after the trigger (which drops any previous one);
         * the JS builds it before, but nothing in between reads it. */
        FmRig rig = voice.rigStore();
        Fm.rigInit(rig, meta.count);
        rig.program = meta.program;
        rig.programLen = meta.programLen;
        Fm.seedGains(rig, meta);
        voice.fmRig = rig;
        rig.voices[0] = voice;
        Control.update(e, voice);   /* a rack's voice answers no controller */

        for (int k = 1; k < meta.count; k++) {
            if (!referenced[k] || !fmSounds(e, ops[k], noteVal, seedVol)) continue;
            Voice op = new Voice();
            seedChildLaneContext(op, voice, chanPan, chanRowPan, voice.panbrelloOffset, chanAzimuth, chanElevation);
            /* Its filter runs at the rack's rate (Fm): said before the
             * trigger makes the first coefficients. */
            op.filterOversample = e.fmOversample;
            triggerNote(e, op, pitchOf(ops[k], noteVal), ops[k].instIdx, rowVolOverride, null);
            op.isLayerChild = true;
            op.partOfNote = voice.noteSerial;
            op.fmOperator = true;
            op.fmParent = voice;
            op.sourceChannel = vi;
            Control.update(e, op);
            op.displayInst = voice.displayInst;
            op.layerRelDetune = ops[k].note(noteVal) - ops[0].note(noteVal);
            op.layerFixedNote = ops[k].fixedPitch ? pitchOf(ops[k], noteVal) : -1;
            op.pitchExcess = ops[k].excess(noteVal);
            op.layerMixGain = 1.0;
            op.layerRelPan = 0;
            op.layerRelElevation = 0;
            op.notePan = voice.notePan;
            op.noteElevation = voice.noteElevation;
            rig.voices[k] = op;
            e.bgPush(op);
        }
        if ((meta.flags & META_FM_RANDOM_PHASE) != 0) Fm.randomPhase(e, rig, noteVal);
        Fm.chooseSummed(e, rig);
        capBackgroundVoices(e);
    }

    /** One voice of a release note (§9.22): a fresh background voice of lane vi,
     *  in the lane's context as `src` — the note let go — left it, struck with
     *  instrument instId at noteVal. Its pan is the instrument's where it has
     *  one, else the note's. */
    private static Voice releaseVoice(Engine e, Voice src, int vi, int instId, double noteVal, int vol, NotePanSeed seed) {
        Voice r = contextVoice(e, src, vi);
        triggerNoteSeed(e, r, noteVal, instId, vol, seed, null);
        r.displayInst = instId;
        return r;
    }

    /** …the voice alone, in its context and in the pool. */
    private static Voice contextVoice(Engine e, Voice src, int vi) {
        Voice r = new Voice();
        seedChildLaneContext(r, src, src.channelPan, src.rowPan, src.panbrelloOffset, src.panAzimuth, src.panElevation);
        r.fader = src.fader;
        r.notePan = src.notePan;
        r.noteElevation = src.noteElevation;
        r.sourceChannel = vi;
        e.bgPush(r);
        return r;
    }

    /** Sound release instrument instId at noteVal and volume `vol` for the note
     *  `src` lets go on lane vi (§9.22, engine spec §5.10), `gain` below its own
     *  level: voices of its own in the background pool, beside whatever the lane
     *  plays next — ghosts from the start, which no later row commands but the
     *  lane's past-note actions, its mute and its fader, and (`follow`: fired
     *  from the lane's own note) its pitch commands until it strikes a new note
     *  (Release). A layered instrument sounds each layer its zones pick as one
     *  such voice (pans and detunes as the layers would have them), an FM rack
     *  as a rack; never armed. The polyphony cap waits for the next tick: this
     *  runs inside the voice loops. */
    static void triggerReleaseNote(Engine e, Voice src, int vi, int instId, double noteVal, int vol,
                                   double gain, boolean follow) {
        if (instId <= 0 || instId > 1023) return;
        e.imixTrig[instId] = true;
        e.releaseCapHold = true;
        releaseNote(e, src, vi, instId, noteVal, vol, gain, follow);
        e.releaseCapHold = false;
    }

    private static void releaseNote(Engine e, Voice src, int vi, int instId, double noteVal, int vol,
                                    double gain, boolean follow) {
        Inst inst = e.instruments[instId];
        NotePanSeed seed = new NotePanSeed();
        if (!inst.isMeta()) {
            if (!Control.sounds(e, vi, instId, noteVal, zoneVol(e, vol), src.relVel)) return;
            Voice r = releaseVoice(e, src, vi, instId, noteVal, vol, seed);
            r.activeAttenGain *= gain;
            r.relFollow = follow;
            return;
        }
        int seedVol = vol >= 0 ? zoneVol(e, vol) : ZONE_VOL_MAX;
        if (inst.isFm()) {
            Voice r = contextVoice(e, src, vi);     /* in the pool first: its operators come after it */
            triggerFmRack(e, r, vi, noteVal, inst, vol, seedVol, false);
            r.displayInst = instId;
            r.activeAttenGain *= gain;
            r.relFollow = follow;       /* its operators follow it as their rack's */
            return;
        }
        if (inst.meta.type != META_TYPE_LAYERED) return;
        Meta.Layer[] layers = new Meta.Layer[META_MAX_LAYERS];
        int nLayers = resolveLayers(e, inst, noteVal, seedVol, layers);
        nLayers = layersSounding(e, vi, layers, nLayers, noteVal, seedVol, src.relVel);
        double basePan = src.notePan, baseElevation = src.noteElevation, l0Pan = 0, l0Elevation = 0;
        for (int k = 0; k < nLayers; k++) {
            Meta.Layer l = layers[k];
            Voice r = releaseVoice(e, src, vi, l.instIdx, pitchOf(l, noteVal), vol, seed);
            /* Named by the release instrument, through its layer's chain first. */
            r.displayInst = instId;
            strikeLayer(e, r, l.instIdx);
            r.pitchExcess = l.excess(noteVal);
            r.layerMixGain = Tables.META_MIX_GAIN[l.mixOctet & 0xff];
            r.activeAttenGain *= gain;
            r.relFollow = follow && !l.fixedPitch;
            r.relFollowOffset = l.note(noteVal) - noteVal;
            /* Layer 0's own pan, where it has one, is the note's; every other
             * layer keeps its place against it (triggerMetaOrNote). */
            if (k == 0) {
                if (seed.present) {
                    basePan = seed.pan; baseElevation = seed.elevation;
                    l0Pan = seed.pan; l0Elevation = seed.elevation;
                }
            } else {
                r.notePan = Spatial.boundNotePan(e, basePan + (seed.present ? seed.pan - l0Pan : 0));
                r.noteElevation = baseElevation + (seed.present ? seed.elevation - l0Elevation : 0);
            }
        }
    }

    /** A layer struck by a controller's move (Control.strikeMoved): one voice of
     *  lane vi beside whatever it plays, in the lane's context as `src` stands. */
    static void triggerStruckLayer(Engine e, Voice src, int vi, int slot, Meta.Layer l, double noteVal, int vol) {
        Voice r = releaseVoice(e, src, vi, l.instIdx, pitchOf(l, noteVal), vol, new NotePanSeed());
        e.imixTrig[slot & 0x3ff] = true;
        r.displayInst = slot;
        strikeLayer(e, r, l.instIdx);
        r.pitchExcess = l.excess(noteVal);
        r.layerMixGain = Tables.META_MIX_GAIN[l.mixOctet & 0xff];
    }

    /** The layers a trigger at noteVal and seedVol picks; a strict table's only
     *  where their instrument has a patch for it. */
    private static int resolveLayers(Engine e, Inst inst, double noteVal, int seedVol, Meta.Layer[] layers) {
        int nLayers = Inst.resolveMetaLayers(inst, noteVal, seedVol, layers);
        if (!inst.meta.strict) return nLayers;
        int n = 0;
        for (int k = 0; k < nLayers; k++) {
            Meta.Layer l = layers[k];
            if (Inst.resolvePatch(e.instruments[l.instIdx], pitchOf(l, noteVal), seedVol) != null) layers[n++] = l;
        }
        return n;
    }

    /** A note volume on the axis every volume range is read against, a zone's,
     *  a layer's, an operator's and a condition's: 0…255, a wide cell's volume
     *  as it stands. A legacy cell's 0…63 is spread over it, each of the 64
     *  staying inside the step of four its number names. */
    static int zoneVol(Engine e, int v) {
        return e.tsWideCells ? iclamp(v, 0, 0xff) : (iclamp(v, 0, 0x3f) * 255 + 31) / 63;
    }

    static void triggerNote(Engine e, Voice voice, double noteVal, int instId, int volOverride, FormantPatch lyricPatch) {
        triggerNoteSeed(e, voice, noteVal, instId, volOverride, new NotePanSeed(), lyricPatch);
    }

    private static boolean plainSample(Inst inst) { return !inst.isMeta() && !inst.isChip() && inst.formant == null; }

    /** What Z $DFFF's strike keeps of the note it is struck on top of: how far
     *  its envelopes have run and whether they are stopped, its key-off and its
     *  fade. */
    private static final class Kept {
        final boolean keyOff, fading;
        final int fadeStep;
        final double volume, mix, mixStep;
        final boolean volOn, panOn, pitchOn, filterOn;
        final double volAt, panAt, pitchAt, filterAt;
        final double[] at = new double[4];

        Kept(Voice v) {
            keyOff = v.keyOff; fading = v.noteFading;
            fadeStep = v.activeFadeoutStep;
            volume = v.fadeoutVolume; mix = v.fadeoutMix; mixStep = v.fadeoutMixStep;
            volOn = v.volEnvOn; panOn = v.panEnvOn; pitchOn = v.pitchEnvOn; filterOn = v.filterEnvOn;
            volAt = v.envVolume; panAt = v.envPan; pitchAt = v.envPitchValue; filterAt = v.envFilterValue;
            at[0] = Envelope.elapsed(v.activeVolEnv, v.envIndex, v.envTimeSec);
            at[1] = Envelope.elapsed(v.activePanEnv, v.envPanIndex, v.envPanTimeSec);
            at[2] = Envelope.elapsed(v.activePitchEnv, v.envPitchIndex, v.envPitchTimeSec);
            at[3] = Envelope.elapsed(v.activeFilterEnv, v.envFilterIndex, v.envFilterTimeSec);
        }

        void restore(Engine e, Voice v) {
            Envelope.seek(e, v, at);
            /* An envelope S $77…$7D stopped stays where it was stopped. */
            v.volEnvOn = volOn;
            v.panEnvOn = panOn;
            v.pitchEnvOn = pitchOn;
            v.filterEnvOn = filterOn;
            if (!volOn) { v.envVolume = volAt; v.envVolMix = volAt; }
            if (!panOn) v.envPan = panAt;
            if (!pitchOn) v.envPitchValue = pitchAt;
            if (!filterOn) v.envFilterValue = filterAt;
            v.noteFading = fading;
            v.fadeoutVolume = volume;
            v.fadeoutMix = mix;
            v.fadeoutMixStep = mixStep;
            v.activeFadeoutStep = fadeStep;
        }
    }

    private static void triggerNoteSeed(Engine e, Voice voice, double noteVal, int instId, int volOverride,
                                        NotePanSeed seed, FormantPatch lyricPatch) {
        /* Envelope carry (§5.3.2): from the note before, let go or not, while it
         * still sounds (IT_MUSIC.ASM AllocateChannel: LastSlaveChannel). */
        boolean mayCarry = voice.active && (instId == 0 || instId == voice.instrumentId);
        /* An OPL channel handed over by maybeSpawnBackgroundForNna (a
         * retrigger the New Note Action cuts) keeps its envelopes, as the
         * chip does — read before anything below marks the voice active. */
        boolean oplCarry = voice.oplCarry && voice.active && voice.opl != null;
        /* …and a PSG pair handed over the same way keeps its envelopes too. */
        boolean psgCarry = voice.psgCarry && voice.active && voice.psg != null;
        /* Z $DFFF: what the strike leaves as it was — taken before the new
         * record comes in, whose envelopes then stand as long into themselves.
         * A sampled voice's only: a layered note, a rack, a chip and a tract
         * start afresh. */
        Kept kept = voice.strikeKeeps && voice.active && !voice.metaForeground && voice.fmRig == null &&
            voice.opl == null && voice.psg == null && voice.formant == null &&
            plainSample(e.instruments[instId != 0 ? instId : voice.instrumentId]) ? new Kept(voice) : null;

        voice.oplCarry = false;
        voice.psgCarry = false;
        voice.pitchExcess = 0.0;   /* a layer's or an operator's is set by its trigger, after this */
        voice.pedalHeld = false;
        voice.relVel = -1;

        if (instId != 0) voice.instrumentId = instId;
        Inst inst = e.instruments[voice.instrumentId];
        int seedVolForLookup = zoneVol(e, volOverride >= 0 ? volOverride :
            instId != 0 ? rowVolumeFromDefault(inst, null, e.volMax) : voice.noteVolume);
        /* The trigger takes its turn among the patches that contain it (§9.11). */
        Patch patch = Inst.takePatch(e, e.instruments[voice.instrumentId], noteVal, seedVolForLookup);
        applyActiveSample(voice, inst, patch);
        /* A formant instrument sung from a chip instrument (§7.6) takes the
         * chip's C2SPD where its sample's rate would be: the pitch is the chip's. */
        Inst formantChip = inst.formant != null ? Formant.chipSource(e, inst) : null;
        if (formantChip != null) voice.activeSamplingRate = Formant.chipRate(formantChip);
        voice.tonePortaTarget = -1;
        voice.portaUnderway = false;
        voice.portaQuick = false;
        voice.fineSlideLag = 0.0;
        voice.samplePos = voice.activeSamplePlayStart;
        voice.forward = true;
        voice.active = true;
        voice.ranOut = false;
        voice.keyOff = kept != null && kept.keyOff;
        Loops.start(voice);
        if (!(mayCarry && Envelope.envCarry(voice.activeVolEnvLoop))) {
            voice.envIndex = 0;
            voice.envTimeSec = 0.0;
            voice.envVolume = dclamp(voice.activeVolEnv[0].value / (double) voice.activeVolEnvMax, 0.0, 1.0);
            voice.envVolMix = voice.envVolume;
            voice.envVolStep = 0.0;
        }
        voice.hasPanEnv = Envelope.envPresent(voice.activePanEnvLoop);
        if (!(mayCarry && Envelope.envCarry(voice.activePanEnvLoop))) {
            voice.envPanIndex = 0;
            voice.envPanTimeSec = 0.0;
            voice.envPan = voice.activePanEnv[0].value / 255.0;
        }
        Envelope.PfBox box = e.pfBox;
        if (!voice.hasPitchEnv) {
            voice.envPitchValue = PITCH_ENV_REST; voice.envPitchIndex = 0; voice.envPitchTimeSec = 0.0;
        } else if (!(mayCarry && Envelope.envCarry(voice.activePitchEnvLoop))) {
            voice.envPitchValue = Envelope.seedPfRole(voice.activePitchEnv, voice.activePitchEnvLoop,
                voice.activePitchEnvSustain, box);
            voice.envPitchIndex = box.idx;
            voice.envPitchTimeSec = box.time;
        }
        if (!voice.hasFilterEnv) {
            voice.envFilterValue = 0.5; voice.envFilterIndex = 0; voice.envFilterTimeSec = 0.0;
        } else if (!(mayCarry && Envelope.envCarry(voice.activeFilterEnvLoop))) {
            voice.envFilterValue = Envelope.seedPfRole(voice.activeFilterEnv, voice.activeFilterEnvLoop,
                voice.activeFilterEnvSustain, box);
            voice.envFilterIndex = box.idx;
            voice.envFilterTimeSec = box.time;
        }
        voice.fadeoutVolume = 1.0;
        voice.fadeoutMix = 1.0;
        voice.fadeoutMixStep = 0.0;
        voice.rampOutSamples = 0;
        voice.rampOutGain = 0.0;
        /* Not on an OPL or PSG voice: its attack IS the chip's envelope. */
        voice.attackRampSamples = inst.isChip() ? 0 : e.attackRampSamples;
        voice.autoVibPhase = 0;
        voice.autoVibTicksSinceTrigger = 0;
        voice.autoVibSmooth.clear();
        voice.nesDpcmCounter = 63;
        voice.right.clear();
        voice.right.nesDpcmCounter = 63;
        /* Invert loop goes on from where it was under a note that names no
         * instrument (§8.4): only ProTracker's sample number moves n_wavestart. */
        if (instId != 0) voice.invertWritePos = 0;
        voice.funkWalk = -1;
        voice.takeInst = 0;
        voice.funkPos = -1;
        voice.funkWindow = -1;
        voice.funkXfade = 0;
        voice.modFunkWindow = -1;
        voice.modFunkXfade = 0;
        voice.randomVolBias = inst.volumeSwing != 0
            ? (int) (e.random() * (2 * inst.volumeSwing + 1)) - inst.volumeSwing : 0;
        /* No louder than the instrument at its full volume: (1 + bias/255) times
         * its global volume stays within 255 (IT_MUSIC.ASM ApplyRandomValues). */
        if (voice.randomVolBias > 0 && inst.instGlobalVolume > 0) {
            int room = 255 * 255 / inst.instGlobalVolume - 255;
            if (voice.randomVolBias > room) voice.randomVolBias = room;
        }
        voice.randomPanBias = inst.panSwing != 0
            ? (int) (e.random() * (2 * inst.panSwing + 1)) - inst.panSwing : 0;
        /* Pitch-pan separation (§4.3): this note's own offset, beside the swing,
         * never written into the note-pan axis — Impulse Tracker adds it to the
         * voice's pan and leaves the channel's alone (IT_MUSIC.ASM
         * InitPlayInstrument), so the next note starts from the lane again.
         * Rounded, not truncated: a twelve-tone key sits between the grid's
         * steps, and an exact 4 must not come out 3. */
        voice.pitchPanBias = inst.pitchPanSeparation != 0
            ? js_round((noteVal - (inst.pitchPanCentre + inst.dPitchPanCentre)) / 4096.0
                       * inst.pitchPanSeparation * 6.0)
            : 0.0;

        seed.present = false;
        seed.pan = 0;
        seed.elevation = 0;
        if (instId != 0) {
            if (patch != null && patch.defaultPan != 0xff) {
                Spatial.applyNotePanSet(e, voice, patch.defaultPan);
                seed.present = true;
            } else if (((voice.activePanEnvLoop >> 7) & 1) != 0) {
                seed.present = true;
                if (e.tsSurroundModel == SURROUND_STEREO) {
                    Spatial.applyNotePanSet(e, voice, inst.defaultPan);
                } else {
                    Spatial.applyNotePanSet(e, voice, inst.defaultAzimuth());
                    Spatial.applyNoteElevation(e, voice, inst.defaultElevation());
                }
            }
            seed.pan = voice.notePan;
            seed.elevation = voice.noteElevation;
        }
        voice.currentCutoff = voice.activeDefaultCutoff;
        voice.currentResonance = voice.activeDefaultResonance;
        voice.filterActive = false;
        voice.filterY1 = 0.0; voice.filterY2 = 0.0; voice.filterX1 = 0.0; voice.filterX2 = 0.0;
        if (voice.harm != null) voice.harm.epoch = 0;   /* the harmonic filter, as the voice's own */
        if (voice.harmOuter != null) voice.harmOuter.epoch = 0;
        voice.filterCutoffCached = -1;
        voice.filterResonanceCached = -1;
        voice.sfCents = Double.NaN; voice.sfCentsLeft = 0; voice.sfQLeft = 0; /* a new note's filter lands at once */
        voice.noteVal = noteVal;
        voice.struckNote = noteVal;
        voice.basePitch = noteVal;
        voice.renderPitch = noteVal;
        voice.amigaPeriod = -1.0;
        voice.linearFreq = -1.0;
        voice.playbackRate = Sampler.computePlaybackRate(e, voice, noteVal, e.tuningRatio);
        if (volOverride >= 0) voice.noteVolume = iclamp(volOverride, 0, e.volMax);
        else if (instId != 0) voice.noteVolume = rowVolumeFromDefault(inst, patch, e.volMax);
        voice.rowVolume = voice.noteVolume;
        voice.snapMixVolume = true;
        voice.volRampSamples = 0;
        voice.volRampStep = 0.0;
        voice.snapPlaybackRate = true;
        voice.snapPan = true;
        /* …and at its lane's fader and elevation: a fresh note has no
         * waveform for a jump to click in. */
        voice.elevCur = Double.NaN;
        voice.faderCur = Double.NaN;
        voice.noteWasCut = false;
        voice.noteFading = false;
        voice.nnaOverride = -1;
        voice.volEnvOn = true;
        voice.panEnvOn = true;
        voice.pitchEnvOn = true;
        voice.filterEnvOn = true;
        if (kept != null) {
            kept.restore(e, voice);
        } else {
            voice.envVolWas = 1.0;
            voice.envPanWas = voice.envFilterWas = 0.5;
            voice.envPitchWas = PITCH_ENV_REST;
        }
        voice.metaForeground = false;
        voice.metaForegroundDetune = 0;
        voice.layerInst = 0;        /* a layered metainstrument's trigger names the layer after this */
        voice.fmRig = null;
        /* The OPL channel (item 209): keyed on here, carried or fresh. */
        if (inst.opl != null) {
            if (voice.opl == null) { voice.opl = voice.oplStore(); voice.opl.init(); }
            Opl.keyOn(voice.opl, inst.opl, oplCarry);
        } else {
            voice.opl = null;
        }
        /* The PSG pair (§7.9): keyed on here, carried or fresh, the voice's
         * own state reused — which keeps an oscillator's internal status from
         * note to note on the lane, unless its X flag resets it at this key-on. */
        if (inst.psg != null) {
            if (voice.psg == null) { voice.psg = voice.psgStore(); voice.psg.init(); }
            Psg.keyOn(voice.psg, inst.psg, psgCarry);
        } else {
            voice.psg = null;
        }
        /* A formant instrument (item 212): every trigger is a fresh syllable. */
        if (inst.formant != null) {
            if (voice.formant == null) { voice.formant = voice.formantStore(); voice.formant.init(); }
            /* A lyric instrument's note sings the syllable its trigger chose. */
            Formant.noteOn(e, voice.formant, lyricPatch != null ? lyricPatch : inst.formant, false);
            Formant.keySource(voice.formant, formantChip);
        } else {
            voice.formant = null;
        }
        /* A restart sets smooth random out from the middle line again, as it puts
         * every other shape back at its start. */
        if (voice.vibratoRetrig) { voice.vibratoLfoPos = 0; voice.vibratoSmooth.clear(); }
        if (voice.tremoloRetrig) { voice.tremoloLfoPos = 0; voice.tremoloSmooth.clear(); }
        if (voice.panbrelloRetrig) { voice.panbrelloLfoPos = 0; voice.panbrelloSmooth.clear(); }
        /* Struck under its lane's controllers (Control). */
        voice.ctlNote = noteVal;
        voice.ctlVol = seedVolForLookup;
        Control.update(e, voice);
        if (voice.ctlPitch != 0.0) {
            voice.playbackRate = Sampler.computePlaybackRate(e, voice, dclamp(noteVal + voice.ctlPitch, 0x20, 0xffff),
                                                             e.tuningRatio);
        }
        /* The mixer moves the playhead by the current rate before it brings that
         * to the target: a note's first frame went by at the last note's rate. */
        voice.currentPlaybackRate = voice.playbackRate;
    }

    private static final class DupKey { int newInstId; double newNote; long newSmpPtr; int newSmpLen; }

    /** What a trigger of (instId, note) sounds on the foreground voice: only
     *  an FM rack shifts it, to operator 0's instrument and detune. Written
     *  into k's newInstId and newNote. */
    private static void principalOf(Engine e, int instId, double note, DupKey k) {
        Inst inst = e.instruments[instId];
        k.newInstId = instId;
        k.newNote = note;
        if (!inst.isFm() || inst.meta.count == 0) return;
        Meta.Layer op0 = inst.meta.layers[0];
        if (op0.instIdx < 1 || op0.instIdx > 1023) return;
        k.newInstId = op0.instIdx;
        k.newNote = op0.pitch(note);
    }

    private static boolean isDuplicate(Engine e, Voice v, DupKey k, boolean bare) {
        Inst existInst = e.instruments[v.instrumentId];
        Inst newInst = e.instruments[k.newInstId];
        /* A voice already ramping out is already gone; a formant voice
         * already into its coda is no duplicate: what the check ends is the
         * VOWEL. */
        if (v.rampOutSamples > 0) return false;
        if (v.formant != null && v.formant.phase >= PHASE_CODA) return false;
        if (bare && existInst.dupCheckType() != DCT_LANE) return false;
        switch (existInst.dupCheckType()) {
        case 1: return v.noteVal == k.newNote && v.instrumentId == k.newInstId;
        case 2:
            /* Formant instruments' "sample" is the pool range they are made from. */
            if (v.formant != null && existInst.formant != null && newInst.formant != null) {
                return existInst.formant.rangeLo == newInst.formant.rangeLo &&
                       existInst.formant.rangeHi == newInst.formant.rangeHi;
            }
            return v.instrumentId == k.newInstId && v.activeSamplePtr == k.newSmpPtr &&
                   v.activeSampleLength == k.newSmpLen;
        case 3: return v.instrumentId == k.newInstId;
        case DCT_LANE: return true;
        default: return false;
        }
    }

    private static void applyDupAction(Engine e, Voice v, boolean isFg, int channel) {
        Inst existInst = e.instruments[v.instrumentId];
        switch (existInst.dupCheckAction()) {
        case 0: {
            /* Ramped out over the incoming note's attack — the foreground
             * voice through a ghost, since the note is about to reuse it — as
             * a New Note Action's cut is. */
            Voice r = isFg ? ghostRig(e, v, channel) : v;
            Release.fire(e, r);
            Sampler.startCutRamp(e, r);
            if (isFg) { v.active = false; capBackgroundVoices(e); }
            break;
        }
        case 1:
            if (Control.hold(e, v, false)) break;   /* the sustain pedal's */
            Release.fire(e, v);
            v.keyOff = true;
            Envelope.applyKeyLift(v, existInst);
            break;
        case 2: Release.fire(e, v); v.noteFading = true; break;
        default: break;
        }
    }

    static void applyDuplicateCheck(Engine e, int channel, int instId, double note) {
        DupKey k = new DupKey();
        /* Type 4, Lane (item 216): a note with no instrument byte is checked
         * too, against the lane's instrument; types 1-3 ask only about a
         * named one. */
        boolean bare = instId == 0;
        if (bare) instId = e.voices[channel].laneInst;
        if (instId == 0) return;
        principalOf(e, instId, note, k);
        Inst newInst = e.instruments[k.newInstId];
        Patch newPatch = Inst.resolvePatch(newInst, k.newNote, ZONE_VOL_MAX);
        k.newSmpPtr = newPatch != null ? newPatch.samplePtr : newInst.samplePtr;
        k.newSmpLen = newPatch != null ? newPatch.sampleLength : newInst.sampleLength;

        Voice fg = e.voices[channel];
        if (fg.active && e.instruments[fg.instrumentId].dupCheckType() != 0 && isDuplicate(e, fg, k, bare)) {
            applyDupAction(e, fg, true, channel);
        }
        for (int i = e.bgCount - 1; i >= 0; i--) {
            Voice bg = e.bg[i];
            if (bg.sourceChannel != channel || !bg.active) continue;
            if (bg.fmOperator) continue;
            if (e.instruments[bg.instrumentId].dupCheckType() == 0) continue;
            if (!isDuplicate(e, bg, k, bare)) continue;
            applyDupAction(e, bg, false, channel);
            if (!bg.active) e.bgRemoveAt(i);
        }
    }

    /** Snapshot the playback-relevant state of src into a fresh background voice. */
    private static Voice ghostVoice(Engine e, Voice src, int channel) {
        Voice v = new Voice();
        v.active = true;
        v.fader = src.fader;
        v.faderCur = src.faderCur; v.faderAim = src.faderAim;
        v.faderStep = src.faderStep; v.faderLeft = src.faderLeft;
        v.elevCur = src.elevCur; v.elevAim = src.elevAim;
        v.elevStep = src.elevStep; v.elevLeft = src.elevLeft;
        v.instrumentId = src.instrumentId;
        v.displayInst = src.displayInst;
        v.layerInst = src.layerInst;
        v.samplePos = src.samplePos;
        v.playbackRate = src.playbackRate;
        v.currentPlaybackRate = src.currentPlaybackRate;
        v.currentPan = src.currentPan;
        v.forward = src.forward;
        v.noteVolume = src.noteVolume;
        v.channelVolume = src.channelVolume;
        v.channelVolumeSet = src.channelVolumeSet;
        v.channelPanSet = src.channelPanSet;
        v.rowVolume = src.rowVolume;
        v.channelPan = src.channelPan;
        v.rowPan = src.rowPan;
        v.panAzimuth = src.panAzimuth;
        v.panElevation = src.panElevation;
        v.notePan = src.notePan;
        v.noteElevation = src.noteElevation;
        v.spatialTargetAz = src.spatialTargetAz;
        v.spatialTargetEl = src.spatialTargetEl;
        v.currentMixVolume = src.currentMixVolume;
        v.attackRampSamples = src.attackRampSamples;
        v.keyOff = src.keyOff;
        v.envIndex = src.envIndex;
        v.envTimeSec = src.envTimeSec;
        v.envVolume = src.envVolume;
        v.envVolMix = src.envVolMix;
        v.envVolStep = src.envVolStep;
        v.envPanIndex = src.envPanIndex;
        v.envPanTimeSec = src.envPanTimeSec;
        v.envPan = src.envPan;
        v.hasVolEnv = src.hasVolEnv;
        v.hasPanEnv = src.hasPanEnv;
        v.hasPitchEnv = src.hasPitchEnv;
        v.envPitchIndex = src.envPitchIndex;
        v.envPitchTimeSec = src.envPitchTimeSec;
        v.envPitchValue = src.envPitchValue;
        v.hasFilterEnv = src.hasFilterEnv;
        v.envFilterIndex = src.envFilterIndex;
        v.envFilterTimeSec = src.envFilterTimeSec;
        v.envFilterValue = src.envFilterValue;
        v.fadeoutVolume = src.fadeoutVolume;
        v.fadeoutMix = src.fadeoutMix;
        v.fadeoutMixStep = src.fadeoutMixStep;
        v.autoVibPhase = src.autoVibPhase;
        v.autoVibTicksSinceTrigger = src.autoVibTicksSinceTrigger;
        v.autoVibSmooth.copyFrom(src.autoVibSmooth);
        v.currentCutoff = src.currentCutoff;
        v.currentResonance = src.currentResonance;
        v.filterSfMode = src.filterSfMode;
        v.filterActive = src.filterActive;
        v.filterA0 = src.filterA0;
        v.filterB0 = src.filterB0;
        v.filterB1 = src.filterB1;
        v.filterY1 = src.filterY1;
        v.filterY2 = src.filterY2;
        /* The note's harmonic filter goes on with it; the lane's voice makes a
         * new one for whatever it plays next. */
        v.harm = src.harm; src.harm = null;
        v.harmOuter = src.harmOuter; src.harmOuter = null;
        v.filterIsBiquad = src.filterIsBiquad;
        v.filterBqB02 = src.filterBqB02;
        v.filterBqB1 = src.filterBqB1;
        v.filterBqA1 = src.filterBqA1;
        v.filterBqA2 = src.filterBqA2;
        v.filterX1 = src.filterX1;
        v.filterX2 = src.filterX2;
        v.filterCutoffCached = src.filterCutoffCached;
        v.filterOversample = src.filterOversample;
        v.filterResonanceCached = src.filterResonanceCached;
        v.sfCents = src.sfCents; v.sfCentsIncr = src.sfCentsIncr; v.sfCentsLeft = src.sfCentsLeft;
        v.sfCentsAim = src.sfCentsAim; v.sfHzAim = src.sfHzAim; v.sfQ = src.sfQ;
        v.sfQIncr = src.sfQIncr; v.sfQLeft = src.sfQLeft; v.sfQAim = src.sfQAim;
        v.randomVolBias = src.randomVolBias;
        v.randomPanBias = src.randomPanBias;
        v.pitchPanBias = src.pitchPanBias;
        v.panbrelloOffset = src.panbrelloOffset;
        v.noteVal = src.noteVal;
        v.struckNote = src.struckNote;
        v.basePitch = src.basePitch;
        v.amigaPeriod = src.amigaPeriod;
        v.linearFreq = src.linearFreq;
        v.volEnvOn = src.volEnvOn;
        v.panEnvOn = src.panEnvOn;
        v.pitchEnvOn = src.pitchEnvOn;
        v.filterEnvOn = src.filterEnvOn;
        v.envVolWas = src.envVolWas; v.envPanWas = src.envPanWas;
        v.envPitchWas = src.envPitchWas; v.envFilterWas = src.envFilterWas;
        v.metaForeground = src.metaForeground;
        v.metaForegroundDetune = src.metaForegroundDetune;
        v.noteFading = src.noteFading;
        v.layerMixGain = src.layerMixGain;
        v.layerRelPan = src.layerRelPan;
        v.layerRelElevation = src.layerRelElevation;
        v.clipMode = src.clipMode;
        v.bitcrusherDepth = src.bitcrusherDepth;
        v.bitcrusherSkip = src.bitcrusherSkip;
        v.bitcrusherCounter = src.bitcrusherCounter;
        v.bitcrusherHeld = src.bitcrusherHeld;
        v.overdriveAmp = src.overdriveAmp;
        v.sourceChannel = channel;
        v.activeSamplePtr = src.activeSamplePtr;
        v.activeSampleLength = src.activeSampleLength;
        v.activeSamplePlayStart = src.activeSamplePlayStart;
        v.activeSampleLoopStart = src.activeSampleLoopStart;
        v.activeSampleLoopEnd = src.activeSampleLoopEnd;
        v.activeSamplingRate = src.activeSamplingRate;
        v.activeSampleDetune = src.activeSampleDetune;
        v.pitchExcess = src.pitchExcess;
        v.activeLoopMode = src.activeLoopMode;
        v.loopList = src.loopList;
        v.loopIdx = src.loopIdx;
        v.loopLeft = src.loopLeft;
        v.loopReleased = src.loopReleased;
        v.funkWindow = src.funkWindow;
        v.modFunkWindow = src.modFunkWindow;
        v.activeVibratoSpeed = src.activeVibratoSpeed;
        v.activeVibratoSweep = src.activeVibratoSweep;
        v.activeVibratoDepth = src.activeVibratoDepth;
        v.activeVibratoRate = src.activeVibratoRate;
        v.activeVibratoWaveform = src.activeVibratoWaveform;
        v.activePatchIndex = src.activePatchIndex;
        v.activeChanCount = src.activeChanCount;
        v.activeChanMode = src.activeChanMode;
        v.activeChanPtr2 = src.activeChanPtr2;
        v.right.copyFrom(src.right);
        v.activeVolEnv = src.activeVolEnv;
        v.activeVolEnvLoop = src.activeVolEnvLoop;
        v.activeVolEnvSustain = src.activeVolEnvSustain;
        v.activeVolEnvMax = src.activeVolEnvMax;
        v.activePanEnv = src.activePanEnv;
        v.activePanEnvLoop = src.activePanEnvLoop;
        v.activePanEnvSustain = src.activePanEnvSustain;
        v.activePitchEnv = src.activePitchEnv;
        v.activePitchEnvLoop = src.activePitchEnvLoop;
        v.activePitchEnvSustain = src.activePitchEnvSustain;
        v.activeFilterEnv = src.activeFilterEnv;
        v.activeFilterEnvLoop = src.activeFilterEnvLoop;
        v.activeFilterEnvSustain = src.activeFilterEnvSustain;
        v.activeFadeoutStep = src.activeFadeoutStep;
        v.fadeWaits = src.fadeWaits;
        v.activeDefaultCutoff = src.activeDefaultCutoff;
        v.activeDefaultResonance = src.activeDefaultResonance;
        v.activeAttenGain = src.activeAttenGain;
        /* The note's release goes with it (§9.22): ghostRig disarms the lane. */
        v.relArmed = src.relArmed;
        v.relInst = src.relInst;
        v.relFlags = src.relFlags;
        v.relDecay = src.relDecay;
        v.relVol = src.relVol;
        v.relNote = src.relNote;
        v.relBase = src.relBase;
        v.relHeld = src.relHeld;
        /* …and what the lane's controllers make of it, its pedal with it. */
        v.pedalHeld = src.pedalHeld;
        v.pedalForce = src.pedalForce;
        v.relVel = src.relVel;
        v.ctlNote = src.ctlNote;
        v.ctlVol = src.ctlVol;
        v.ctlOn = src.ctlOn;
        v.ctlPitch = src.ctlPitch;
        v.ctlVibrato = src.ctlVibrato;
        v.ctlVibratoHz = src.ctlVibratoHz;
        v.ctlGain = src.ctlGain;
        v.ctlPan = src.ctlPan;
        v.fxPan = src.fxPan;
        v.fxCut = src.fxCut;
        v.fxRes = src.fxRes;
        v.ctlCutoff = src.ctlCutoff;
        v.ctlResonance = src.ctlResonance;
        /* An OPL channel is the voice's whole sound and state: the ghost takes
         * a copy, clock and envelopes and all. A formant ghost keeps saying
         * the syllable it was saying, into its coda once released. */
        if (src.opl != null) { v.oplStore().copyFrom(src.opl); v.opl = v.oplStore; }
        if (src.psg != null) { v.psgStore().copyFrom(src.psg); v.psg = v.psgStore; }
        if (src.formant != null) { v.formantStore().copyFrom(src.formant); v.formant = v.formantStore; }
        return v;
    }

    /** Ghost `voice` into the background pool — and, for an FM rack, its operands. */
    private static Voice ghostRig(Engine e, Voice voice, int channel) {
        Voice bg = ghostVoice(e, voice, channel);
        e.bgPush(bg);
        voice.relArmed = false;     /* the ghost has the note now, and its release */
        FmRig rig = voice.fmRig;
        if (rig == null) return bg;
        FmRig copy = bg.rigStore();
        Fm.rigClone(copy, rig);
        bg.fmRig = copy;
        copy.voices[0] = bg;
        for (int k = 1; k < rig.count; k++) {
            Voice src = rig.voices[k];
            if (src == null || !src.active) continue;
            Voice op = ghostVoice(e, src, channel);
            op.isLayerChild = true;
            op.fmOperator = true;
            op.fmParent = bg;
            op.layerRelDetune = src.layerRelDetune;
            op.layerFixedNote = src.layerFixedNote; /* a FIXED operand stays fixed (item 278) */
            op.layerPitchMod = 0;
            op.layerMixGain = src.layerMixGain;
            copy.voices[k] = op;
            e.bgPush(op);
        }
        return bg;
    }

    /** Apply New Note Action `nna` to a freshly spawned ghost. */
    private static void releaseGhost(Engine e, Voice bg, int nna) {
        /* The note's key has left the lane, whatever happens to its sound. */
        Release.key(e, bg);
        if (nna == 1) {
            Release.fire(e, bg);
            Sampler.startCutRamp(e, bg);
        } else if (nna == 0 || nna == 4) {
            Envelope.keyOff(e, bg, false);
        } else if (nna == 3) {
            Release.fire(e, bg);
            bg.noteFading = true;
        }
    }

    static void maybeSpawnBackgroundForNna(Engine e, Voice voice, int channel, int incomingInst) {
        /* An effector's key is silent: its notes are displaced (Effector.restruck). */
        if (!voice.active || voice.fxKey) return;
        if (incomingInst == 0) incomingInst = voice.laneInst;
        int nna = voice.nnaOverride >= 0 ? voice.nnaOverride : e.instruments[voice.instrumentId].newNoteAction();
        if (nna == 1 && voice.opl != null && voice.fmRig == null &&
            e.instruments[incomingInst].isOpl()) {
            /* An OPL note cut by an OPL note is a retrigger of the same
             * channel (§5.5.2): no ghost, no ramp; triggerNote picks it up. */
            voice.oplCarry = true;
            return;
        }
        if (nna == 1 && voice.psg != null && voice.fmRig == null &&
            e.instruments[incomingInst].isPsg()) {
            /* A PSG note cut by a PSG note re-keys the same pair, as OPL does (§5.5.4). */
            voice.psgCarry = true;
            return;
        }
        Voice bg = ghostRig(e, voice, channel);
        releaseGhost(e, bg, nna);
        capBackgroundVoices(e);
    }

    /** One voice of lane vi's note, for Q's retrigger: false = restart in place. */
    private static boolean handOffOne(Engine e, Voice v, int vi, int override) {
        Inst inst = e.instruments[v.instrumentId];
        if (!inst.retrigFollowsNna()) return false;
        int nna = override >= 0 ? override : inst.newNoteAction();
        /* An OPL or PSG note cut by a note of its own instrument is the chip
         * keying the same channel on again: no ghost — the plain restart. */
        if (nna == 1 && (v.opl != null || v.psg != null) && v.fmRig == null) return false;
        boolean armed = v.relArmed;
        releaseGhost(e, ghostRig(e, v, vi), nna);
        /* …and the note restarted is struck afresh: its own release, held from now. */
        if (armed) { v.relArmed = true; v.relHeld = 0.0; }
        v.retrigFresh = true;
        v.attackRampSamples = inst.isChip() ? 0 : e.attackRampSamples;
        return true;
    }

    /** Q's retrigger on lane vi, before the restart (spec §5.7, §6 step 13):
     *  every sounding voice of the note whose OWN instrument sets byte 186
     *  bit 6 hands its sound to the background pool per the New Note Action
     *  (the lane's S $73…$76 override first), then restarts as a fresh
     *  trigger does. Layer children first, the foreground last; FM operands
     *  go with their carrier. The pool is capped once, at the end, so the
     *  scan never sees it shrink. */
    static void retrigHandOff(Engine e, Voice voice, int vi) {
        int override = voice.nnaOverride;
        int n = e.bgCount;
        for (int i = 0; i < n; i++) {
            Voice bg = e.bg[i];
            if (bg.fmOperator || !bg.active || !Spatial.isSoundingChild(e, bg, vi)) continue;
            handOffOne(e, bg, vi, override);
        }
        if (voice.active && handOffOne(e, voice, vi, override) && voice.fmRig != null) {
            for (int i = 0; i < n; i++) {
                Voice op = e.bg[i];
                if (!op.fmOperator || !Spatial.isSoundingChild(e, op, vi)) continue;
                op.retrigFresh = true;
                op.attackRampSamples = e.instruments[op.instrumentId].isChip() ? 0 : e.attackRampSamples;
            }
        }
        if (e.bgCount > n) capBackgroundVoices(e);
    }

    static void applyPastNoteAction(Engine e, int channel, int action) {
        /* Only the ghosts there were: a release these let go is a ghost of the
         * lane too, and starts after them (§9.22). */
        int n = e.bgCount;
        switch (action) {
        case 0:
            /* Ramped out, as every cut is; an FM operand ends with its carrier. */
            for (int i = 0; i < n; i++) {
                Voice bg = e.bg[i];
                if (bg.sourceChannel == channel && !bg.fmOperator) { Release.fire(e, bg); Sampler.startCutRamp(e, bg); }
            }
            break;
        case 1:
            for (int i = 0; i < n; i++) {
                Voice bg = e.bg[i];
                if (bg.sourceChannel == channel) Envelope.keyOff(e, bg, false);
            }
            break;
        case 2:
            for (int i = 0; i < n; i++) {
                Voice bg = e.bg[i];
                if (bg.sourceChannel == channel) { Release.fire(e, bg); bg.noteFading = true; }
            }
            break;
        default:
            break;
        }
    }

    static void applyVolColumn(Engine e, Voice v, int value, int sel) {
        int dirBit = e.tsWideCells ? 0x80 : 0x20;
        switch (sel) {
        case 0:
            v.noteVolume = iclamp(value, 0, e.volMax);
            v.rowVolume = v.noteVolume;
            break;
        case 1: v.volColSlideUp = value; break;
        case 2: v.volColSlideDown = value; break;
        case 3: {
            if (value == 0) return;
            int mag = value & (dirBit - 1);
            v.noteVolume = (value & dirBit) != 0 ? imin(v.noteVolume + mag, e.volMax) : imax(v.noteVolume - mag, 0);
            v.rowVolume = v.noteVolume;
            break;
        }
        default: break;
        }
    }

    static void applyPanColumn(Engine e, Voice v, int value, int sel) {
        switch (sel) {
        case 0:
            Spatial.applyNotePanSet(e, v, (value << 2) | (value >> 4));
            break;
        case 1: v.panColSlideRight = value; break;
        case 2: v.panColSlideLeft = value; break;
        case 3: {
            if (value == 0) return;
            int mag = value & 0x1f;
            Spatial.applyNotePanSlide(e, v, (value & 0x20) != 0 ? mag : -mag);
            break;
        }
        default: break;
        }
    }

    private static boolean zSlides(int op, int arg) {
        /* Z $Dxxx is plumbing and Z $Exxx the fadeout, not a slide (Effects OP_Z). */
        return op == OP_Z && (arg & 0xfff) != 0 && (arg & 0xf000) != 0xe000 && (arg & 0xf000) != 0xd000;
    }

    private static boolean rowSlidesSpatially(Cell row) {
        return zSlides(row.effect, row.effectArg) || zSlides(row.effect2, row.effectArg2);
    }

    static void applyPanColumnWide(Engine e, Voice v, Cell row) {
        switch (row.panEff) {
        case 0:
            if (rowSlidesSpatially(row)) {
                v.spatialTargetAz = row.azimuth;
                v.spatialTargetEl = e.tsSurroundModel == SURROUND_SPATIAL ? row.elevation : 0;
            } else {
                Spatial.applyNotePanSet(e, v, row.azimuth);
                Spatial.applyNoteElevation(e, v, row.elevation);
            }
            break;
        case 1: v.panColSlideRight = row.azimuth & 0xff; break;
        case 2: v.panColSlideLeft = row.azimuth & 0xff; break;
        case 3: {
            int mag = row.azimuth & 0xff;
            if (mag == 0) return;
            Spatial.applyNotePanSlide(e, v, (row.azimuth & 0x100) != 0 ? mag : -mag);
            break;
        }
        default: break;
        }
    }

    /* ── an effector's notes (Effector) ── */

    /** Lane vi's voice becomes a KEY: silent, at `note`, with the volume and the
     *  pan its instrument gives a note (a number beside it) or the lane's own.
     *  `seed`: that pan. */
    static void triggerFxKey(Engine e, int vi, double note, int instId, int vol, NotePanSeed seed) {
        Voice v = e.voices[vi];
        if (v.relArmed) Release.fire(e, v);
        if (instId != 0) v.laneInst = instId;
        releaseLayerChildren(e, vi);
        Fm.dropFmOperators(e, vi);
        Release.unfollow(e, vi);
        v.active = v.ranOut = false;
        v.noteSerial = ++e.noteSerial;
        v.displayInst = v.laneInst;
        v.panbrelloOffset = 0;
        /* What sounds a note's own voice: the instrument itself, or the first
         * layer or operator of a table that takes it. */
        Inst inst = e.instruments[v.laneInst & 0x3ff];
        double at = note;
        if (inst.isFm()) {
            if (inst.meta.count > 0) inst = e.instruments[inst.meta.layers[0].instIdx & 0x3ff];
        } else if (inst.isMeta() && inst.meta.type == META_TYPE_LAYERED) {
            Meta.Layer[] layers = new Meta.Layer[META_MAX_LAYERS];
            if (Inst.resolveMetaLayers(inst, note, ZONE_VOL_MAX, layers) != 0) {
                at = pitchOf(layers[0], note);
                inst = e.instruments[layers[0].instIdx & 0x3ff];
            }
        }
        boolean meta = inst.isMeta();
        Patch patch = meta ? null : Inst.resolvePatch(inst, at, ZONE_VOL_MAX);
        if (vol < 0 && instId != 0) vol = meta ? e.volMax : rowVolumeFromDefault(inst, patch, e.volMax);
        if (vol < 0) vol = v.noteVolume;
        v.instrumentId = 0;
        triggerNote(e, v, note, 0, vol, null);
        v.activeFadeoutStep = 0;        /* it lasts while a note of its does */
        v.hasVolEnv = v.hasPanEnv = v.hasPitchEnv = v.hasFilterEnv = false;
        v.layerMixGain = 1.0;
        v.layerRelDetune = v.layerRelPan = v.layerRelElevation = 0;
        v.layerFixedNote = -1;
        v.isLayerChild = false;
        v.fxKey = true;
        if (instId != 0 && !meta) {
            if (patch != null && patch.defaultPan != 0xff) {
                Spatial.applyNotePanSet(e, v, patch.defaultPan);
            } else if (((inst.panEnvLoop >> 7) & 1) != 0) {
                if (e.tsSurroundModel == SURROUND_STEREO) {
                    Spatial.applyNotePanSet(e, v, inst.defaultPan);
                } else {
                    Spatial.applyNotePanSet(e, v, inst.defaultAzimuth());
                    Spatial.applyNoteElevation(e, v, inst.defaultElevation());
                }
            }
        }
        seed.pan = v.notePan;
        seed.elevation = v.noteElevation;
    }

    /** A voice for an effector's note on lane vi, in its key's context and in the
     *  pool; not yet struck. */
    private static Voice fxVoice(Engine e, Voice key, int vi) {
        Voice r = new Voice();
        seedChildLaneContext(r, key, key.channelPan, key.rowPan, key.panbrelloOffset, key.panAzimuth, key.panElevation);
        r.sourceChannel = vi;
        e.bgPush(r);
        return r;
    }

    /** Voice r, just struck for an effector: a child of lane vi's key at its place
     *  against it, or for an echo a ghost where the lane stands now. */
    private static void fxTag(Engine e, Voice key, Voice r, Effector.Note t, NotePanSeed seed, double detune,
                              boolean fixed, int slot) {
        boolean own = seed.present && !t.bare;
        r.fader = key.fader;
        r.displayInst = slot;
        r.fxSerial = t.serial;
        r.fxLine = t.line;
        r.fxVol = t.frac;
        r.partOfNote = 0;
        r.layerRelPan = (own ? seed.pan - t.seedPan : 0) + t.pan;
        r.layerRelElevation = own ? seed.elevation - t.seedElevation : 0;
        r.notePan = Spatial.boundNotePan(e, (t.echo && !key.fxKey ? t.seedPan : key.notePan) + r.layerRelPan);
        r.noteElevation = key.noteElevation + r.layerRelElevation;
        r.snapPan = true;
        if (t.echo) return;
        r.isLayerChild = true;
        r.layerRelDetune = t.offset + detune;
        r.layerFixedNote = fixed ? r.noteVal : -1;
        r.layerPitchMod = key.pitchModDelta;
    }

    /** Strike `noteVal` with instrument instId for lane vi's effector: one voice,
     *  a voice a layer, or a rack, in the background pool. A plain instrument's
     *  lyrics go on by a syllable a strike. */
    static void triggerFxNote(Engine e, int vi, int instId, double noteVal, Effector.Note t) {
        Voice key = e.voices[vi];
        int vol = iclamp((int) js_round(key.noteVolume * t.frac), 0, e.volMax);
        if (instId <= 0 || instId > 1023) return;
        Inst inst = e.instruments[instId];
        NotePanSeed seed = new NotePanSeed();
        e.imixTrig[instId] = true;
        if (!inst.isMeta()) {
            Voice r = fxVoice(e, key, vi);
            triggerNoteSeed(e, r, noteVal, instId, vol, seed, lyricTrigger(key, inst, 0, false));
            fxTag(e, key, r, t, seed, 0.0, false, instId);
            Release.arm(e, r, instId, noteVal);
            return;
        }
        int seedVol = zoneVol(e, vol);
        if (inst.isFm()) {
            Voice r = fxVoice(e, key, vi);
            triggerFmRack(e, r, vi, noteVal, inst, vol, seedVol, false);
            fxTag(e, key, r, t, seed, inst.meta.layers[0].detune + inst.meta.layers[0].dDetune, false, instId);
            r.metaForeground = false;
            Release.arm(e, r, instId, noteVal);
            return;
        }
        if (inst.meta.type != META_TYPE_LAYERED) return;
        Meta.Layer[] layers = new Meta.Layer[META_MAX_LAYERS];
        int nLayers = resolveLayers(e, inst, noteVal, seedVol, layers);
        nLayers = layersSounding(e, vi, layers, nLayers, noteVal, seedVol, -1);
        for (int k = 0; k < nLayers; k++) {
            Meta.Layer l = layers[k];
            Voice r = fxVoice(e, key, vi);
            triggerNoteSeed(e, r, pitchOf(l, noteVal), l.instIdx, vol, seed, null);
            fxTag(e, key, r, t, seed, l.note(noteVal) - noteVal, l.fixedPitch, instId);
            strikeLayer(e, r, l.instIdx);
            r.pitchExcess = l.excess(noteVal);
            r.layerMixGain = Tables.META_MIX_GAIN[l.mixOctet & 0xff];
            if (k == 0) Release.arm(e, r, instId, noteVal);
        }
    }

    /** What line `line` of lane vi's effector still sounds (-1: all its lines)
     *  gives way to its next note, by the instrument's New Note Action or the
     *  lane's. */
    static void fxDisplace(Engine e, int vi, int line) {
        int override = e.voices[vi].nnaOverride, n = e.bgCount;
        for (int i = 0; i < n; i++) {
            Voice b = e.bg[i];
            if (b.fxSerial == 0 || !b.isLayerChild || b.fmOperator || b.sourceChannel != vi) continue;
            if (line >= 0 && b.fxLine != line) continue;
            b.isLayerChild = false;
            b.layerPitchMod = 0;
            if (b.active) releaseGhost(e, b, override >= 0 ? override : e.instruments[b.instrumentId].newNoteAction());
        }
    }

    /** A held step's volume and pan (below 0: left alone), of voice v's note. */
    static void fxVoiceMoved(Engine e, Voice v, double vol, double pan) {
        Voice key = e.voices[v.sourceChannel];
        if (vol >= 0.0) {
            v.fxVol = vol / 255.0;
            v.noteVolume = iclamp((int) js_round(key.noteVolume * v.fxVol), 0, e.volMax);
            v.rowVolume = iclamp((int) js_round(key.rowVolume * v.fxVol), 0, e.volMax);
        }
        if (pan >= 0.0) {
            v.layerRelPan = pan - 128.0;
            v.notePan = Spatial.boundNotePan(e, key.notePan + v.layerRelPan);
        }
    }
}
