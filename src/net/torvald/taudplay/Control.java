/*
 * Lane controllers — the commands ! @ # $ % ^ (note effects §8), and the
 * `IMod` section that says what an instrument makes of them (file format
 * §9.25, engine spec §5.11; taudplay-c control.c).
 *
 * A lane holds five controllers, as a MIDI channel holds its own: the
 * modulation wheel (CC 1), the breath controller (CC 2), aftertouch, the foot
 * pedal (CC 4) and the sustain pedal (CC 64), each 0…127 or — until a command
 * sets it — not set. A row's commands act BEFORE its note (row, called by the
 * row pass), so a note is struck under the controllers its own row gives. Only
 * sampled voices answer: a chip, a formant voice and an FM rack pass every one
 * of them by. Every sampled voice of the lane does — its own, its layers', its
 * ghosts' and its releases'.
 *
 * The SUSTAIN pedal needs no section: down (64 and up), it holds every key-off
 * the lane's sampled voices are given until it comes up (hold).
 *
 * What the others do is the instrument's to say. An `IMod` entry holds ITEMS,
 * each over a range of pitches and volumes:
 *
 *   a CONDITION: played as a layer or as a release instrument, the instrument
 *   sounds only while a controller lies in a range — a piano's pedal-down
 *   samples beside its pedal-up ones; with the TRIGGER mark, it sounds when
 *   the controller moves into the range, and never with a note;
 *
 *   a ROUTE: a controller moves the pitch, the vibrato's depth, the volume,
 *   the pan or the filter of the instrument's voices, by an amount, along a
 *   curve. A route adds the difference from where the controller RESTS (the
 *   value the instrument was built at), so an instrument whose lane has set
 *   nothing sounds exactly as it does without the section.
 *
 * Copyright (C) 2026 CuriousTorvald. Licensed under the GNU Lesser General
 * Public License version 3 or later — see COPYING.LESSER.
 */
package net.torvald.taudplay;

import static net.torvald.taudplay.C.*;

final class Control {
    private Control() {}

    /* A lane's controllers, in the order `IMod` numbers its sources (file
     * format §9.25): what a command can set, then the release velocity, which
     * belongs to the note let go. */
    static final int MODULATION = 0, BREATH = 1, AFTERTOUCH = 2, FOOT = 3, SUSTAIN = 4;
    static final int SOURCES = 5;
    static final int RELEASE = SOURCES;
    /** No command has set it: it rests where the instrument says. */
    static final int UNSET = 0xff;

    /* What an `IMod` item is (§9.25). */
    private static final int CONDITION = 0, PITCH = 1, VIBRATO = 2, VOLUME = 3, PAN = 4, CUTOFF = 5,
        RESONANCE = 6, GAIN = 7;

    private static final int HEADER = 8;
    private static final int ITEM = 16;
    /** An item's byte 5: its volumes are whole ones, 0…255. */
    private static final int ITEM_VOL8 = 0x01;

    /** A condition (a…b its range) or a route (a its curve), over a range of
     *  pitches and volumes. */
    private static final class Item {
        int kind, src;
        boolean trigger;
        int a, b, rest;
        int amount;             /* signed */
        int param, noteLo, noteHi;
        int volLo, volHi, vLo, vHi;     /* as a patch's volume range */
    }

    /** One instrument's entry. */
    static final class Mod {
        private Item[] items;
        private int count;
        private boolean conditions, triggers, routes;
    }

    /* ── the section ── */

    private static int rd16(byte[] b, int o) { return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8); }

    /** Install the whole `IMod` payload s[off … off+len) (len 0 = none). An
     *  entry whose guard does not match the names (the `INam` payload) is left
     *  out. An entry of a version this engine does not know, or with a
     *  reserved bit set, ends the read, keeping what came before; a second
     *  entry for one instrument is ignored. */
    static void set(Engine e, byte[] s, int off, int len, byte[] names, int namesOff, int namesLen) {
        java.util.Arrays.fill(e.instMod, null);
        boolean[] seen = new boolean[1024];
        for (int o = 0; o + HEADER <= len; ) {
            int at = off + o;
            int id = rd16(s, at), guard = rd16(s, at + 2), n = rd16(s, at + 6);
            int p = at + HEADER;
            if ((id & ~0x3ff) != 0 || s[at + 4] != 0 || s[at + 5] != 0) break;
            if (o + HEADER + (long) n * ITEM > len) break;
            o += HEADER + n * ITEM;
            if (seen[id]) continue;
            seen[id] = true;
            if (id == 0 || n == 0) continue;
            if (guard != Release.nameCrc(0xffff, names, namesOff, namesLen, id)) continue;
            Mod m = new Mod();
            m.items = new Item[n];
            for (int k = 0; k < n; k++, p += ITEM) {
                Item it = new Item();
                it.kind = s[p] & 0xff;
                it.src = s[p + 1] & 0x7f;
                it.trigger = (s[p + 1] & 0x80) != 0;
                it.a = s[p + 2] & 0xff;
                it.b = s[p + 3] & 0xff;
                it.rest = s[p + 4] & 0x7f;
                it.amount = (short) rd16(s, p + 6);
                it.param = rd16(s, p + 8);
                it.noteLo = rd16(s, p + 10);
                it.noteHi = rd16(s, p + 12);
                it.volLo = s[p + 14] & 0xff;
                it.volHi = s[p + 15] & 0xff;
                if ((s[p + 5] & ITEM_VOL8) != 0) {
                    it.vLo = it.volLo & 3;
                    it.volLo >>= 2;
                    it.vHi = 3 - (it.volHi & 3);
                    it.volHi >>= 2;
                }
                /* An item of a kind this engine does not know is passed over;
                 * a condition on a source it does not know never holds
                 * (value), and a route from one is no route. */
                if (it.kind > GAIN || (it.kind != CONDITION && it.src >= SOURCES)) continue;
                if (it.kind != CONDITION) m.routes = true;
                else if (it.trigger) m.triggers = true;
                else m.conditions = true;
                m.items[m.count++] = it;
            }
            e.instMod[id] = m;
        }
    }

    /* ── the lane ── */

    /** A sampled voice: what the controllers are for. */
    private static boolean isSampler(Voice v) {
        return v.opl == null && v.psg == null && v.formant == null && v.fmRig == null && !v.fmOperator;
    }

    /** The value an item reads on lane vi: the controller's, or where it rests
     *  while nothing has set it; the release velocity is the let-go note's. */
    private static int value(Engine e, int vi, Item it, int relVel) {
        if (it.src == RELEASE) return relVel >= 0 ? relVel : it.rest;
        if (it.src > RELEASE) return -1;
        int v = vi >= 0 && vi < MAX_VOICES ? e.voices[vi].laneCtl[it.src] : UNSET;
        return v == UNSET ? it.rest : v;
    }

    private static boolean inScope(Item it, double note, int vol) {
        return note >= it.noteLo && note < it.noteHi + 1 &&
            PitchExt.volInRange(vol, it.volLo, it.vLo, it.volHi, it.vHi);
    }

    /** Does instrument instId, a layer or a release instrument, sound a note
     *  of lane vi at this pitch and volume (0…255)? An instrument with a
     *  trigger never sounds with a note. */
    static boolean sounds(Engine e, int vi, int instId, double note, int vol, int relVel) {
        Mod m = e.instMod[instId & 0x3ff];
        if (m == null) return true;
        if (m.triggers) return false;
        if (!m.conditions) return true;
        for (int k = 0; k < m.count; k++) {
            Item it = m.items[k];
            if (it.kind != CONDITION || !inScope(it, note, vol)) continue;
            int x = value(e, vi, it, relVel);
            if (x < it.a || x > it.b) return false;
        }
        return true;
    }

    /** A velocity, 0…127, as the volume of a cell. */
    static int volume(Engine e, int vel) { return (vel * e.volMax * 2 + 127) / 254; }

    /** The lane's controller `src` has moved from `was` to `now`: every layer
     *  of the lane's instrument with a trigger the move went INTO is struck,
     *  while the rest of its conditions hold — at the trigger's own pitch (the
     *  lane's note where it names none), as loud as the controller's value. */
    private static void strikeMoved(Engine e, int vi, int src, int was, int now) {
        Voice lane = e.voices[vi];
        int slot = lane.displayInst != 0 ? lane.displayInst : lane.instrumentId;
        Inst inst = e.instruments[slot & 0x3ff];
        if (!inst.isMeta() || inst.meta.type != META_TYPE_LAYERED) return;
        for (int k = 0; k < inst.meta.count; k++) {
            Meta.Layer l = inst.meta.layers[k];
            if (l.instIdx < 1 || l.instIdx > 1023) continue;
            Mod m = e.instMod[l.instIdx];
            if (m == null || !m.triggers) continue;
            for (int i = 0; i < m.count; i++) {
                Item it = m.items[i];
                int from = was == UNSET ? it.rest : was;
                boolean holds = true;
                if (it.kind != CONDITION || !it.trigger || it.src != src) continue;
                if (now < it.a || now > it.b || (from >= it.a && from <= it.b)) continue;
                for (int j = 0; j < m.count && holds; j++) {
                    Item c = m.items[j];
                    if (c.kind != CONDITION || c.trigger) continue;
                    int x = value(e, vi, c, -1);
                    holds = x >= c.a && x <= c.b;
                }
                if (!holds) continue;
                Trigger.triggerStruckLayer(e, lane, vi, slot, l, it.param != 0 ? it.param : lane.noteVal, volume(e, now));
                break;      /* once a move, whatever it entered */
            }
        }
    }

    /** Every sampled voice of lane vi takes the controllers as they now stand. */
    private static void laneMoved(Engine e, int vi) {
        Voice lane = e.voices[vi];
        if (lane.active) { update(e, lane); Filter.refreshVoiceFilter(e, lane); }
        for (int i = 0; i < e.bgCount; i++) {
            Voice bg = e.bg[i];
            if (!bg.active || bg.sourceChannel != vi || !isSampler(bg)) continue;
            update(e, bg);
            Filter.refreshVoiceFilter(e, bg);
        }
    }

    /** The pedal is up: every note of lane vi it held is released now — the
     *  lane's own first, then its layers and its ghosts. */
    private static void pedalUp(Engine e, int vi) {
        int n = e.bgCount;      /* a release these let go starts after them */
        Voice lane = e.voices[vi];
        if (lane.pedalHeld) { lane.pedalHeld = false; if (lane.active) Envelope.keyOffNow(e, lane, lane.pedalForce); }
        for (int i = 0; i < n; i++) {
            Voice bg = e.bg[i];
            if (!bg.pedalHeld || bg.sourceChannel != vi) continue;
            bg.pedalHeld = false;
            if (bg.active) Envelope.keyOffNow(e, bg, bg.pedalForce);
        }
    }

    /** One slot's command: its values into `want` (−1 = left alone), `^`'s
     *  delay and velocity onto the lane. A value over $7F sets nothing. */
    private static void readCommand(Voice lane, int[] want, int op, int arg, int ext, boolean hasExt) {
        int hi = (arg >> 8) & 0xff, lo = arg & 0xff;
        int first, second;
        switch (op) {
        case OP_BANG: first = MODULATION; second = AFTERTOUCH; break;
        case OP_AT: first = MODULATION; second = BREATH; break;
        case OP_HASH: first = MODULATION; second = SUSTAIN; break;
        case OP_DOLLAR: first = AFTERTOUCH; second = FOOT; break;
        case OP_PERCENT: first = BREATH; second = FOOT; break;
        case OP_CARET:
            if (hi <= 0x7f) lane.keyOffDelay = hi;
            if (lo <= 0x7f) lane.rowRelVel = lo;
            return;
        default: return;
        }
        if (hi <= 0x7f) want[first] = hi;
        if (lo <= 0x7f) want[second] = lo;
        if (hasExt && (op == OP_BANG || op == OP_AT)) {
            if (((ext >> 8) & 0xff) <= 0x7f) want[FOOT] = (ext >> 8) & 0xff;
            if ((ext & 0xff) <= 0x7f) want[SUSTAIN] = ext & 0xff;
        }
    }

    private static boolean isControl(int op) {
        return op == OP_BANG || op == OP_AT || op == OP_HASH || op == OP_DOLLAR || op == OP_PERCENT || op == OP_CARET;
    }

    /** The row's controller commands on lane vi, before its note (Row). Slot 2
     *  is applied after slot 1, so where both set one controller, its is the
     *  value that stands. */
    static void row(Engine e, int vi, Cell row) {
        Voice lane = e.voices[vi];
        int op1 = row.effect, op2 = e.tsWideCells ? row.effect2 : 0;
        boolean moved = false;
        lane.keyOffDelay = -1;
        lane.rowRelVel = -1;
        if (!isControl(op1) && !isControl(op2)) return;
        int[] want = new int[SOURCES];
        java.util.Arrays.fill(want, -1);
        readCommand(lane, want, op1, row.effectArg, row.effectArg2, op2 == OP_COLON);
        readCommand(lane, want, op2, row.effectArg2, row.effectArg, op1 == OP_COLON);
        /* All of them stand before any of them acts: a trigger's other
         * conditions read the row's own values. */
        for (int s = 0; s < SOURCES; s++) {
            int was = lane.laneCtl[s];
            if (want[s] < 0 || want[s] == was) { want[s] = -1; continue; }
            lane.laneCtl[s] = want[s];
            want[s] = was;
            moved = true;
        }
        if (!moved) return;
        if (want[SUSTAIN] >= 0 && lane.laneCtl[SUSTAIN] < 64) pedalUp(e, vi);
        laneMoved(e, vi);
        for (int s = 0; s < SOURCES; s++) if (want[s] >= 0) strikeMoved(e, vi, s, want[s], lane.laneCtl[s]);
        Trigger.capBackgroundVoices(e);
    }

    /** A key-off reaches voice v: does the sustain pedal hold it? A held
     *  note's KEY release sounds now (§9.22), the rest of its release when the
     *  pedal comes up. */
    static boolean hold(Engine e, Voice v, boolean force) {
        int vi = v.laneOf();
        if (vi < 0 || vi >= MAX_VOICES) return false;
        /* The key-off's own velocity (`^`), kept until the note is let go. */
        if (v.relVel < 0) v.relVel = e.voices[vi].rowRelVel;
        int pedal = e.voices[vi].laneCtl[SUSTAIN];
        if (pedal == UNSET || pedal < 64 || !v.active || v.keyOff || !isSampler(v)) return false;
        if (!v.pedalHeld) {
            v.pedalHeld = true;
            v.pedalForce = force;
            Release.key(e, v);
        }
        return true;
    }

    /* ── the routes ── */

    /** A controller value through a route's curve, 0…1 (−1…1 bipolar): the
     *  SoundFont's modulator curves (2.04 §8.2.4) by their own bits — 0…1 the
     *  type (linear, concave, convex, switch), 2 the direction reversed, 3
     *  bipolar. */
    private static double curve(int bits, int value) {
        double x = value / 127.0;
        if ((bits & 4) != 0) x = 1.0 - x;
        if ((bits & 8) != 0) {
            double s = 2.0 * x - 1.0, u = fabs(s), y;
            switch (bits & 3) {
            case 1: y = u >= 1.0 ? 1.0 : dmin(1.0, -(40.0 / 96.0) * js_log10(1.0 - u)); break;
            case 2: y = u <= 0.0 ? 0.0 : dmax(0.0, 1.0 + (40.0 / 96.0) * js_log10(u)); break;
            case 3: y = 1.0; break;
            default: y = u; break;
            }
            return s < 0.0 ? -y : y;
        }
        switch (bits & 3) {
        case 1: return x >= 1.0 ? 1.0 : dmin(1.0, -(40.0 / 96.0) * js_log10(1.0 - x));
        case 2: return x <= 0.0 ? 0.0 : dmax(0.0, 1.0 + (40.0 / 96.0) * js_log10(x));
        case 3: return x >= 0.5 ? 1.0 : 0.0;
        default: return x;
        }
    }

    private static void clearRoutes(Voice v) {
        v.ctlOn = false;
        v.ctlPitch = v.ctlVibrato = v.ctlVibratoHz = v.ctlPan = 0.0;
        v.ctlGain = 1.0;
        v.ctlCutoff = v.ctlResonance = 0;
    }

    /** What the lane's controllers make of voice v: once a tick, at its
     *  trigger, and on a row that moves one. */
    static void update(Engine e, Voice v) {
        Mod m = e.instMod[v.instrumentId & 0x3ff];
        boolean fx = Effector.voice(e, v);      /* an effector's own part, for any voice */
        boolean routes = m != null && m.routes && isSampler(v);
        if (!routes && !fx) { if (v.ctlOn) clearRoutes(v); return; }
        double pitch = 0, vib = 0, hz = 0, cB = 0, lin = 0, pan = 0, cut = 0, res = 0;
        int vi = v.laneOf();
        for (int k = 0; routes && k < m.count; k++) {
            Item it = m.items[k];
            if (it.kind == CONDITION || !inScope(it, v.ctlNote, v.ctlVol)) continue;
            if (it.kind == VIBRATO && it.param != 0) hz = it.param / 256.0;
            int x = value(e, vi, it, v.relVel);
            if (x == it.rest) continue;
            double d = it.amount * (curve(it.a, x) - curve(it.a, it.rest));
            switch (it.kind) {
            case PITCH: pitch += d; break;
            case VIBRATO: vib += d; break;
            case VOLUME: cB += d; break;
            case PAN: pan += d; break;
            case CUTOFF: cut += d; break;
            case RESONANCE: res += d; break;
            case GAIN: lin += d; break;
            default: break;
            }
        }
        v.ctlOn = true;
        v.ctlPitch = pitch * 4096.0 / 1200.0;
        v.ctlVibrato = vib * 4096.0 / 1200.0;
        v.ctlVibratoHz = hz;
        v.ctlGain = (cB == 0.0 ? 1.0 : js_pow(10.0, cB / 200.0)) * dmax(0.0, 1.0 + lin / 1000.0);
        v.ctlPan = pan * 255.0 / 1000.0 + v.fxPan;
        v.ctlCutoff = (int) (js_round(cut) + v.fxCut);
        v.ctlResonance = (int) (js_round(res) + v.fxRes);
    }

    /** The filter's cutoff with the routes on it, in the voice's own units
     *  (Filter). A filter that is off is opened from the top: 13500 cents, or
     *  Impulse Tracker's $FE. */
    static int cutoff(Voice v, int cut) {
        int off = v.filterSfMode ? 0xffff : 255, top = v.filterSfMode ? 13500 : 254, max = off - 1;
        double d = v.filterSfMode ? v.ctlCutoff : v.ctlCutoff / 25.0;
        if (d < 0.0 || (d > 0.0 && cut < off)) return iclamp((cut >= off ? top : cut) + (int) js_round(d), 0, max);
        return cut;
    }

    /** …and its resonance. */
    static int resonance(Voice v, int res) {
        int off = v.filterSfMode ? 0xffff : 255, max = off - 1;
        double d = v.filterSfMode ? v.ctlResonance : v.ctlResonance * 16.0 / 15.0;
        if (d != 0.0) return iclamp((res >= off ? 0 : res) + (int) js_round(d), 0, max);
        return res;
    }
}
