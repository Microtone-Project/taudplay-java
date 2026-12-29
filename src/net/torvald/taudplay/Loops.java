/*
 * Sample loop lists — the `ILup` section (file format §9.23, engine spec
 * §8.2 "Loop lists"; taudplay-c loops.c).
 *
 * A record's or a patch's sample has one loop in its sixteen-bit fields. An
 * `ILup` entry gives it a LIST of loops instead, each forward or ping-pong,
 * repeated a number of times (0 = for as long as it is open), and OPEN in a
 * phase of the note: always, held only (until the note's release), or after
 * release only — and its length and play start in 32 bits. Impulse Tracker's
 * sustain loop and loop are the list [sustain, held only], [loop, after
 * release only].
 *
 * The voice walks the list (start, release, spent): it keeps a CURRENT loop
 * and the repeats left on it, and its active loop start, end and mode ARE the
 * current loop's — so every reader of the active loop (the sampler, funk
 * repeat, the invert mask, a formant source, an FM rack's random phase) sees
 * one loop, as ever. Past the end of the list the loop mode is 0 and the
 * voice plays out.
 *
 * A forward loop may CROSSFADE (§8.2 "Loop crossfades"): over the last frames
 * before its end, on a pass that will jump, the frames one loop length back
 * fade in, so the jump lands where the fade has arrived (Sampler.loopXfadeMix).
 *
 * An entry is guarded by a CRC-16 of the sixteen-bit sample fields it stands
 * in for; an entry whose guard does not match the record or patch as it is
 * now is not attached, and the sample plays its sixteen-bit fields. Entries
 * are (re)attached whenever a record, a patch list or the section loads
 * (apply). A list is never written once made, so a voice may go on playing
 * one the engine has replaced.
 *
 * Copyright (C) 2026 CuriousTorvald. Licensed under the GNU Lesser General
 * Public License version 3 or later — see COPYING.LESSER.
 */
package net.torvald.taudplay;

import static net.torvald.taudplay.C.*;

final class Loops {
    private Loops() {}

    static final int LIST_MAX = 8;
    static final int PHASE_ALWAYS = 0;
    static final int PHASE_HELD = 1;
    static final int PHASE_RELEASED = 2;

    private static final int HEADER = 16;
    private static final int LOOP = 12;

    static final class Loop {
        int start, end;         /* frames; end exclusive */
        int dir;                /* 1 forward, 2 ping-pong: the voice's loop mode */
        int phase;              /* PHASE_* */
        int count;              /* repeats before the note goes on; 0 = for the phase */
        int xfade;              /* crossfade, frames (forward only; clamped to the loop and its start) */
        boolean xfadePower;     /* equal-power crossfade, else linear */
    }

    /** One entry: the loops of an instrument's own sample, or of a patch's. */
    static final class List {
        int inst, patch;        /* patch −1 = the record's own sample */
        int guard;
        int length, playStart, n;
        final Loop[] loops = new Loop[LIST_MAX];
    }

    private static long rdU32(byte[] b, int o) {
        return (b[o] & 0xffL) | ((b[o + 1] & 0xffL) << 8) | ((b[o + 2] & 0xffL) << 16) | ((b[o + 3] & 0xffL) << 24);
    }
    private static int rdU16(byte[] b, int o) { return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8); }

    /** The guard (§9.23): CRC-16/CCITT-FALSE over the pointer, the length, the
     *  play start, the loop start and end as they stand in the file, then the
     *  loop mode with its sustain bit. */
    private static int loopGuard(long ptr, int len, int playStart, int loopStart, int loopEnd, int loopMode) {
        byte[] b = {
            (byte) ptr, (byte) (ptr >> 8), (byte) (ptr >> 16), (byte) (ptr >> 24),
            (byte) len, (byte) (len >> 8), (byte) playStart, (byte) (playStart >> 8),
            (byte) loopStart, (byte) (loopStart >> 8), (byte) loopEnd, (byte) (loopEnd >> 8),
            (byte) (loopMode & 0x07),
        };
        return PitchExt.crc16(0xffff, b, 0, b.length);
    }

    /** Attach to one instrument's record and patches the entries whose guards
     *  match them as they are now; detach the rest. */
    static void apply(Engine e, Inst inst) {
        boolean plain = inst.meta == null && inst.opl == null && inst.psg == null && inst.formant == null;
        inst.loops = null;
        for (int i = 0; i < inst.patchCount; i++) inst.extraPatches[i].loops = null;
        for (List l : e.loopLists) {
            if (l.inst != inst.index) continue;
            if (l.patch < 0) {
                if (!plain || inst.loops != null) continue;
                if (l.guard != loopGuard(inst.samplePtr, inst.sampleLength, inst.samplePlayStart,
                                         inst.sampleLoopStart, inst.sampleLoopEnd, inst.loopMode)) continue;
                inst.loops = l;
            } else if (l.patch < inst.patchCount) {
                Patch p = inst.extraPatches[l.patch];
                if (p.loops != null) continue;
                if (l.guard != loopGuard(p.samplePtr, p.sampleLength, p.playStart,
                                         p.loopStart, p.loopEnd, p.loopMode)) continue;
                p.loops = l;
            }
        }
    }

    /** Install the whole `ILup` payload s[off … off+len) (len 0 = none) and
     *  attach it. An entry a reader cannot know — a later version, a reserved
     *  bit, more than eight loops, a reserved direction or phase — or one that
     *  runs off the end ends the read, keeping what came before. An INVALID
     *  entry (a loop that does not end after its start and within the sample,
     *  a second one for a record or patch) is skipped. */
    static void set(Engine e, byte[] s, int off, int len) {
        java.util.ArrayList<List> lists = new java.util.ArrayList<>();
        int o = 0;
        while (o + HEADER <= len) {
            int at = off + o;
            int id = rdU16(s, at);
            int patch = rdU16(s, at + 2);
            int version = s[at + 6] & 0xff;
            int n = s[at + 7] & 0xff;
            boolean valid = true, stop = false;
            if ((id & ~0x3ff) != 0 || version != 0 || n > LIST_MAX) break;
            if (o + HEADER + n * LOOP > len) break;
            List l = new List();
            l.inst = id;
            l.patch = patch == 0xffff ? -1 : patch;
            l.guard = rdU16(s, at + 4);
            l.length = (int) rdU32(s, at + 8);
            l.playStart = (int) rdU32(s, at + 12);
            l.n = n;
            if (l.length < 0 || l.playStart < 0) valid = false;     /* past 2^31 − 1 */
            for (int k = 0; k < n; k++) {
                int q = at + HEADER + k * LOOP;
                long a = rdU32(s, q), b = rdU32(s, q + 4);
                int mode = s[q + 8] & 0xff;
                int dir = mode & 0x03, phase = (mode >> 2) & 0x03;
                int xfade = rdU16(s, q + 10);
                if (dir == 0 || dir == 3 || phase == 3 || (mode & 0xe0) != 0) { stop = true; break; }
                if (!(b > a) || b > (l.length & 0xffffffffL) || l.length < 0) valid = false;
                Loop lp = new Loop();
                lp.start = (int) a;
                lp.end = (int) b;
                lp.dir = dir;
                lp.phase = phase;
                lp.count = s[q + 9] & 0xff;
                /* A crossfade reaches back one loop length from the frames
                 * before the end: no longer than the loop, nor than the frames
                 * before its start. A ping-pong loop has none. */
                if (dir == 1 && b > a) {
                    long most = b - a < a ? b - a : a;
                    lp.xfade = xfade < most ? xfade : (int) most;
                    lp.xfadePower = (mode & 0x10) != 0;
                }
                l.loops[k] = lp;
            }
            if (stop) break;
            o += HEADER + n * LOOP;
            if (!valid) continue;
            boolean second = false;
            for (List had : lists) if (had.inst == l.inst && had.patch == l.patch) { second = true; break; }
            if (!second) lists.add(l);
        }
        e.loopLists = lists.toArray(new List[0]);
        for (int i = 0; i < 1024; i++) apply(e, e.instruments[i]);
    }

    /** Come into after-release loop L wherever the playhead is (§8.2): a
     *  playhead past its end, moving forwards, or below a ping-pong loop's
     *  start, moving backwards, lands where the loop would have brought it. */
    private static void enterWrapped(Voice v, Loop l) {
        double len = (double) (l.end - l.start), r;
        if (len < 1.0) len = 1.0;
        if (v.forward && v.samplePos >= l.end) {
            if (l.dir == 1) {
                v.samplePos = l.start + fmod(v.samplePos - l.end, len);
            } else {
                r = fmod(v.samplePos - l.end, 2.0 * len);
                if (r < len) { v.samplePos = l.end - r; v.forward = false; }
                else v.samplePos = l.start + (r - len);
            }
        } else if (!v.forward && l.dir == 2 && v.samplePos < l.start) {
            r = fmod(l.start - v.samplePos, 2.0 * len);
            if (r < len) { v.samplePos = l.start + r; v.forward = true; }
            else v.samplePos = l.end - (r - len);
        }
    }

    /** Make the first open loop at index k or after the current one. */
    private static void settle(Voice v, int k) {
        List list = v.loopList;
        for (; k < list.n; k++) {
            Loop l = list.loops[k];
            boolean open = l.phase == PHASE_ALWAYS ||
                (l.phase == PHASE_HELD && !v.loopReleased) ||
                (l.phase == PHASE_RELEASED && v.loopReleased);
            if (!open) continue;
            if (l.phase == PHASE_RELEASED) enterWrapped(v, l);
            else if (v.forward && v.samplePos >= l.end) continue;   /* passed over */
            v.loopIdx = k;
            v.loopLeft = l.count == 0 ? -1 : l.count;   /* −1: for as long as it is open */
            v.activeSampleLoopStart = l.start;
            v.activeSampleLoopEnd = l.end;
            v.activeLoopMode = l.dir;
            if (l.dir == 1) v.forward = true;
            return;
        }
        v.loopIdx = list.n;
        v.loopLeft = 0;
        v.activeLoopMode = 0;
        v.forward = true;
    }

    /** At a trigger, or when an instrument byte re-binds a sounding note: from
     *  the first loop, as the note stands. */
    static void start(Voice v) {
        if (v.loopList == null) return;
        v.loopReleased = v.keyOff;
        settle(v, 0);
    }

    /** The note's release: a held-only current loop gives way to the next open
     *  one; any other goes on. */
    static void release(Voice v) {
        List list = v.loopList;
        v.loopReleased = true;
        if (list == null || v.loopIdx >= list.n) return;
        if (list.loops[v.loopIdx].phase == PHASE_HELD) settle(v, v.loopIdx + 1);
    }

    /** The current loop's repeats have run out at its end: the playhead goes
     *  on past it, under the next open loop. */
    static void spent(Voice v) {
        if (v.loopList == null || v.loopIdx >= v.loopList.n) return;
        settle(v, v.loopIdx + 1);
    }
}
