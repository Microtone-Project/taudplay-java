/*
 * Release triggers — the `IRel` section (file format §9.22, engine spec
 * §5.10; taudplay-c release.c).
 *
 * An instrument may name a RELEASE INSTRUMENT, sounded when its note is let
 * go: a piano's damper, a string's fret noise, the breath after a brass note.
 * A lane's note is ARMED when it is struck (arm, from Trigger.triggerMetaOrNote:
 * the voice the note was struck on carries what the release needs), and FIRED
 * once, at the first musical event that lets it go (fire): a key-off, a fade
 * or a cut — by the pattern in any of its forms, by a New Note Action, a
 * past-note action or a duplicate check, by a new note struck on the lane.
 * The release then sounds as voices of its own in the background pool, beside
 * whatever the lane plays next (Trigger.triggerReleaseNote).
 *
 * The KEY flag fires it when the note's KEY leaves the lane even though the
 * note sounds on — a New Note Action of "continue" or a Q retrigger's hand-off
 * (key), Taud's sustain pedal; without it such a note keeps its release until
 * it is itself released in the background (S $71, S $72, …). The LIVE flag
 * drops the release of a note that has already fallen silent.
 *
 * A release fired from the lane's own note FOLLOWS the lane's pitch commands —
 * the row's E and F slides, coarse and fine, and its G or L portamento, aimed
 * at the row's note plus the release's own place against the note — until the
 * lane strikes a new note (unfollow). The released note SOUNDS ON through its
 * release: a G or L with a note and no instrument, on a lane whose own voice
 * has gone quiet while a release follows it, is that note's portamento — it
 * bends the release and triggers nothing (Row). With an instrument it is a
 * strike, as any note with an instrument is.
 *
 * What does not count, and disarms instead: a stop, a seek, a reset, the
 * polyphony limit taking a voice. A release is never armed itself (a release
 * instrument has no release).
 *
 * Copyright (C) 2026 CuriousTorvald. Licensed under the GNU Lesser General
 * Public License version 3 or later — see COPYING.LESSER.
 */
package net.torvald.taudplay;

import static net.torvald.taudplay.C.*;

final class Release {
    private Release() {}

    static final int KEY = 0x0001;
    static final int LIVE = 0x0002;

    /** One instrument's release trigger. */
    static final class Entry { int inst, flags, decay; }

    private static int rdU16(byte[] b, int o) { return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8); }

    /** The CRC, carried on from `crc`, of an instrument's `INam` entry in
     *  names[off … off+len): the `idx`th run of the table between $1E
     *  separators (no entry = the empty name). */
    static int nameCrc(int crc, byte[] names, int off, int len, int idx) {
        int p = 0, n = 0;
        while (n < idx) {
            while (p < len && names[off + p] != 0x1e) p++;
            if (p >= len) return crc;
            p++;
            n++;
        }
        int start = p;
        while (p < len && names[off + p] != 0x1e) p++;
        return PitchExt.crc16(crc, names, off + start, p - start);
    }

    /** The guard (§9.22): CRC-16/CCITT-FALSE over the instrument's name, $1E,
     *  the release instrument's name. */
    private static int guard(byte[] names, int off, int len, int id, int rel) {
        int crc = nameCrc(0xffff, names, off, len, id);
        crc = PitchExt.crc16(crc, new byte[] { 0x1e }, 0, 1);
        return nameCrc(crc, names, off, len, rel);
    }

    /** Install the whole `IRel` payload s[off … off+len) (len 0 = none). An
     *  entry whose guard does not match the names (the `INam` payload) is left
     *  out. An entry with a reserved bit set ends the read, keeping what came
     *  before; a second entry for one instrument is ignored. */
    static void set(Engine e, byte[] s, int off, int len, byte[] names, int namesOff, int namesLen) {
        java.util.Arrays.fill(e.release, null);
        boolean[] seen = new boolean[1024];
        for (int o = 0; o + 12 <= len; o += 12) {
            int at = off + o;
            int id = rdU16(s, at);
            int rel = rdU16(s, at + 2);
            int flags = rdU16(s, at + 4);
            int decay = rdU16(s, at + 6);
            int guard = rdU16(s, at + 8);
            int reserved = rdU16(s, at + 10);
            if ((id & ~0x3ff) != 0 || (rel & ~0x3ff) != 0 || (flags & ~(KEY | LIVE)) != 0 || reserved != 0) break;
            if (seen[id]) continue;
            seen[id] = true;
            if (rel == 0 || id == 0) continue;
            if (guard != guard(names, namesOff, namesLen, id, rel)) continue;
            Entry r = new Entry();
            r.inst = rel;
            r.flags = flags;
            r.decay = decay;
            e.release[id] = r;
        }
    }

    /** Arm voice v — the voice a lane's note was just struck on, at `note`
     *  with instrument `instId` (the lane's: a metainstrument's own id) — with
     *  that instrument's release, or disarm it. */
    static void arm(Engine e, Voice v, int instId, double note) {
        v.relArmed = false;
        if (instId <= 0 || instId > 1023 || !v.active) return;
        Entry r = e.release[instId];
        if (r == null) return;
        v.relArmed = true;
        v.relInst = r.inst;
        v.relFlags = r.flags;
        v.relDecay = r.decay;
        v.relVol = v.noteVolume;
        v.relNote = note;
        v.relBase = v.noteVal;
        v.relHeld = 0.0;
    }

    /** Has the note on v already fallen silent (the LIVE flag's test)? Ended,
     *  cut (ramped out, or S $C's volume cut), or faded all the way out. */
    private static boolean noteSilent(Voice v) {
        return !v.active || v.rampOutSamples > 0 || v.noteWasCut ||
            ((v.keyOff || v.noteFading) && v.fadeoutVolume <= 0.0);
    }

    /** The note on v is let go: its release sounds, once — judged (LIVE) on
     *  the note as it stands before the event that lets it go, so every caller
     *  fires BEFORE it keys off, fades or cuts. Held t seconds, the release
     *  starts t × decay ÷ 16 dB below its own level. */
    static void fire(Engine e, Voice v) {
        if (!v.relArmed) return;
        v.relArmed = false;
        if ((v.relFlags & LIVE) != 0 && noteSilent(v)) return;
        int vi = v.laneOf();
        if (vi < 0 || vi >= MAX_VOICES) return;
        double note = dclamp(v.relNote + (v.noteVal - v.relBase), 0x20, 0xffff);
        double db = v.relHeld * v.relDecay / 16.0;
        double gain = db > 0.0 ? js_pow(10.0, -db / 20.0) : 1.0;
        /* Only the lane's own note hands the lane's pitch commands on: a
         * ghost's release rings where its note was left.
         * `^`'s release velocity, where the key-off gave one, is the release's. */
        Trigger.triggerReleaseNote(e, v, vi, v.relInst, note,
                                   v.relVel >= 0 ? Control.volume(e, v.relVel) : v.relVol, gain, v == e.voices[vi]);
    }

    /** The KEY of the note on v leaves its lane while the note may sound on (a
     *  New Note Action's hand-off to the background): a KEY release sounds
     *  now; any other waits for the note itself to be released. */
    static void key(Engine e, Voice v) {
        if (v.relArmed && (v.relFlags & KEY) != 0) fire(e, v);
    }

    /** Once a tick: every armed note has been held one tick longer (its key is
     *  down, sounding or not); and the polyphony cap a release start put off
     *  (Trigger.triggerReleaseNote runs inside the voice loops) lands. */
    static void tick(Engine e, double tickSec) {
        for (int i = 0; i < MAX_VOICES; i++) if (e.voices[i].relArmed) e.voices[i].relHeld += tickSec;
        for (int i = 0; i < e.bgCount; i++) if (e.bg[i].relArmed) e.bg[i].relHeld += tickSec;
        if (e.releaseCapDue) {
            e.releaseCapDue = false;
            Trigger.capBackgroundVoices(e);
        }
    }

    /** The release voices following lane vi. */
    private static boolean follows(Voice b, int vi) {
        return b.active && b.relFollow && b.sourceChannel == vi;
    }

    /** A new row on lane vi: its followers' slides end with the row, as the
     *  lane's own do (Row's per-row reset). */
    static void followRowStart(Engine e, int vi) {
        for (int i = 0; i < e.bgCount; i++) {
            Voice b = e.bg[i];
            if (!follows(b, vi)) continue;
            b.slideMode = 0;
            b.slideArg = 0;
        }
    }

    /** The lane's effect slot `op` has just been applied to `lane`: a pitch
     *  command reaches its followers with the argument the lane resolved (its
     *  memory, after the slot, holds it). */
    static void followEffect(Engine e, Voice lane, int vi, int op) {
        if (op != OP_E && op != OP_F && op != OP_G && op != OP_L && op != OP_Z) return;    /* (Z $D000) */
        for (int i = 0; i < e.bgCount; i++) {
            Voice b = e.bg[i];
            if (!follows(b, vi)) continue;
            if (op == OP_E || op == OP_F) Effects.applyEffectRow(e, b, vi, op, lane.mem.ef, 0, false);
            else b.tonePortaSpeed = lane.tonePortaSpeed;
        }
    }

    /** A G or L row with a note on lane vi: its followers glide towards it,
     *  each at its own place against the note. */
    static void followGlide(Engine e, int vi, double note) {
        for (int i = 0; i < e.bgCount; i++) {
            Voice b = e.bg[i];
            if (follows(b, vi)) b.tonePortaTarget = dclamp(note + b.relFollowOffset, 0x20, 0xffff);
        }
    }

    /** Does a release still follow lane vi? Then the lane's note sounds on
     *  through it, its own voice quiet or not. */
    static boolean following(Engine e, int vi) {
        for (int i = 0; i < e.bgCount; i++) if (follows(e.bg[i], vi)) return true;
        return false;
    }

    /** Lane vi strikes a new note: what still rings of the last is left alone. */
    static void unfollow(Engine e, int vi) {
        for (int i = 0; i < e.bgCount; i++) {
            if (e.bg[i].sourceChannel == vi) e.bg[i].relFollow = false;
        }
    }

    /** Every lane and its ghosts are silenced by something that is not music
     *  (a stop, a seek): their notes will have no release. */
    static void disarmAll(Engine e) {
        for (int i = 0; i < MAX_VOICES; i++) e.voices[i].relArmed = false;
        for (int i = 0; i < e.bgCount; i++) {
            if (e.bg[i].sourceChannel >= 0 && e.bg[i].sourceChannel < MAX_VOICES) e.bg[i].relArmed = false;
        }
    }
}
