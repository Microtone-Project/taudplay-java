/*
 * Effectors — the commands a … z, and the `PEfc` section that says what each
 * of them is (file format §9.26, engine spec §5.12; taudplay-c effector.c).
 *
 * An effector belongs to the NOTE it stands beside: a cell's `a $xxxx` strikes
 * its note through effector a, and later rows' `a` give it a new argument. The
 * argument's digits, shared out among four CONTROLS, move what the effector
 * names (pitch, volume, a knob of the player below), along a curve and, if it
 * says so, fading back over time.
 *
 * With a chord or steps, the effector PLAYS the note: the lane's own voice
 * becomes a silent KEY (Voice.fxKey), and what sounds are notes struck against
 * it, each a layer child of the key — so the lane's slides, vibrato, columns,
 * cut, fade and retrigger, and the next note's New Note Action, reach them as
 * they reach a metainstrument's layers. An echo is a ghost of its own.
 *
 * One table of steps says what is struck: the knobs write every cell of it, the
 * dice move what the knobs wrote, and a typed cell is exact. Two clocks deal the
 * rows out — even steps, or a polyrhythm's layers of equal beats — on a LINE
 * each (one, or one a layer). The place in the cycle is a PHASE, whole cycles
 * from the strike, so a change of speed moves no step that has been; it is read
 * at every frame, not every tick (5 against 4 falls between the ticks).
 *
 * Left with the tracker: the audition through an effector, an effector edited
 * while its note sounds, the chase's reset and the log of what was struck.
 *
 * Copyright (C) 2026 CuriousTorvald. Licensed under the GNU Lesser General
 * Public License version 3 or later — see COPYING.LESSER.
 */
package net.torvald.taudplay;

import static net.torvald.taudplay.C.*;

final class Effector {
    private static final int C_NOTE = 0, C_OCT = 1, C_DEG = 2, C_CENTS = 3, C_VOL = 4, C_PAN = 5, C_GATE = 6,
        C_LATE = 7, C_CHANCE = 8, C_THROW = 9;
    private static final int N_REST = -1, N_TIE = -2, N_ALL = -3, N_ORDER = -4, N_OWN = -5;
    private static final int O_DOWN = 1, O_UPDOWN = 2, O_LISTED = 3, O_RANDOM = 4, O_ALL = 5, O_HELD = 6, ORDERS = 7;
    private static final int F_CHORD = 1, F_STEPS = 2, F_POLY = 4, F_LOOP = 8, F_TICKS = 16, F_KEEP = 32, F_DICE = 64,
        F_WANDER = 128, F_AGAIN = 256, F_ECHO = 512, F_PINGPONG = 1024;
    private static final int U_ROWS = 0, U_MS = 2;
    private static final int T_PITCH = 1, T_VOLUME = 2, T_PAN = 3, T_CUTOFF = 4, T_RESONANCE = 5,
        T_DEGREES = 8, T_OCTAVE = 9, T_INVERSION = 10, T_STRUM = 11,
        T_ORDER = 16, T_OCTAVES = 17, T_SPEED = 18, T_GATE = 19, T_SWING = 20, T_BEND = 21, T_VOLDEPTH = 22,
        T_PANWIDTH = 23,
        T_DICE = 24, T_CHANCE = 25,
        T_THROW = 28, T_REPEATS = 29, T_FALL = 30, T_ECHOPITCH = 31;

    private static final int FX_VERSION = 1;
    private static final int FX_HEAD = 8;                       /* an entry's header */
    private static final int FX_DEFS = 26;
    private static final int FX_LAYERS = 6;
    private static final int FX_NOTES = 6;
    private static final int FX_BEATS = 32;
    private static final int FX_STEPS = 64;
    private static final int FX_LIST = 48;
    private static final int FX_ACTS = 4;
    private static final int FX_AHEAD = 5;
    private static final int FX_PENDING = 4096;
    private static final double FX_EPS = 1e-9;
    private static final double FX_OPEN = 1e300;
    private static final double ANCHOR = 20480.0;

    private static final class ChordNote { boolean on, degrees; int oct, vol; double value; }
    private static final class Chord {
        int scope, degree, n;
        double pitch;
        final ChordNote[] note = new ChordNote[FX_NOTES];
    }
    private static final class Layer {
        boolean on;
        int beats, hits, turn, plays, oct, vol, pan, late, drift;
        double swing;
        int marked, marks;
    }
    private static final class TypedCell { int mask, note, oct, deg, cents, vol, pan, gate, late, chance, thrown; }
    /** A control: what it moves, the digits (0…1) it runs between, from what to
     *  what, and the ticks it holds and takes to wear off (0: never). */
    private static final class Mod { int target, f, df; double g, start, end, from, to, dg, hold, over; }

    private static final class Def {
        int flags, alloc, inverse, order, octaves = 1, len, gate = 100, bend, volShape, volDepth, panShape, panWidth,
            strum, chance = 100;
        final int[] unit = new int[2], num = { 1, 1 }, den = { 1, 1 };  /* the even clock's step, the polyrhythm's cycle */
        double swing = 0.5;
        int thrown, repeats, fall, echoUnit, echoNum = 1, echoDen = 1, echoPitch;
        int seed = 1;                       /* the shuffled order draws on it, dice or none */
        final int[] by = new int[8];
        final Mod[] mod = { new Mod(), new Mod(), new Mod(), new Mod() };
        double period = 4096.0;
        int nDegrees, nChords, nLayers, nCells;
        double[] degree;
        Chord[] chord;
        final Layer[] layer = new Layer[FX_LAYERS];
        TypedCell[] cell = new TypedCell[0];
        final short[] even = new short[FX_STEPS];                       /* where a cell is typed, or -1 */
        final short[][] poly = new short[FX_LAYERS][FX_BEATS];
        int lastTyped;                      /* the even table's last typed row, plus one */

        Def() {
            for (int i = 0; i < FX_LAYERS; i++) layer[i] = new Layer();
            java.util.Arrays.fill(even, (short) -1);
            for (short[] p : poly) java.util.Arrays.fill(p, (short) -1);
        }
    }

    /** A command in force on a note: its effector, the controls' values 0…1, and
     *  the ticks since it was given. */
    private static final class Act { int def; final double[] v = new double[4]; double age; }

    private static final class Line {
        int nHits, nextHit, nextLoop, nAhead;
        /* The coming rows, for one may be later than the next. */
        final int[] aheadHit = new int[FX_AHEAD], aheadLoop = new int[FX_AHEAD];
        final double[] aheadAt = new double[FX_AHEAD];
        int serial;                         /* the note it holds, 0 for none */
        double endAt, gate;
        boolean struck;                     /* …struck on this very tick (F_TICKS) */
    }

    /** A row of the cycle: its line, its beat there, its place in the shared order. */
    private static final class Hit {
        final int line, i;
        int shared, own, n;
        Hit(int line, int i) { this.line = line; this.i = i; }
    }

    /** What the effectors make of one lane's note. */
    private static final class Play {
        final int vi;
        final int[] rowDef = { -1, -1 }, rowArg = new int[2];   /* the row's commands, till its note is dealt with */
        final Act[] act = { new Act(), new Act(), new Act(), new Act() };
        int nAct;
        double pitch, gain, pan, cut, res;  /* what the controls make of the whole note, this tick */
        boolean on, fresh, drain, bare;
        int def;
        int key, keys;                      /* this key's number on its lane, for the dice, and the next's */
        double note;                        /* the key as struck; `from`: where its chord stands */
        double from;
        double pos, rate;                   /* the phase at the tick's start, and a tick's worth of it */
        int nOff;
        final int[] listed = new int[FX_NOTES], offVol = new int[FX_NOTES];
        final double[] off = new double[FX_NOTES];
        int nLines, nRows;
        final Line[] line = new Line[FX_LAYERS];
        final Hit[] hit = new Hit[FX_LAYERS * FX_BEATS];
        final short[][] lineHit = new short[FX_LAYERS][FX_STEPS];
        /* The pan and the elevation the key's instrument gave it. */
        final Trigger.NotePanSeed seed = new Trigger.NotePanSeed();

        Play(int vi) {
            this.vi = vi;
            for (int i = 0; i < FX_LAYERS; i++) line[i] = new Line();
        }

        void stop() { on = false; drain = false; nAct = 0; }

        Act actOf(int def) {
            for (int i = 0; i < nAct; i++) if (act[i].def == def) return act[i];
            return null;
        }
    }

    /** A row as it is played: what the knobs, the dice and the typing make of it. */
    private static final class RowOut {
        int note, oct, deg;
        double cents, vol, pan, gate, late, chance, thrown;
        boolean out;
    }

    private static final int P_STRUM = 0, P_ECHO = 1, P_END = 2;
    private static final class Pend {
        int kind, vi, line, inst;
        int serial;
        double at, note, frac, pan, dur;
    }

    /** One strike of an effector, as Trigger.triggerFxNote takes it. */
    static final class Note {
        int line, serial;
        double offset, frac, pan;           /* against the key's pitch; of its volume; −128…127 */
        double seedPan, seedElevation;
        boolean bare, echo;
    }

    private final Def[] def = new Def[FX_DEFS];
    private final Play[] play = new Play[MAX_VOICES];
    private Pend[] pend = new Pend[64];
    private int nPend;
    private int serial;
    private double due = 2.0;               /* the next event, as a part of this tick; 2: none in it */
    /* Scratch: an order's notes and octaves, pair by pair; rowBeat's second answer. */
    private final int[] list = new int[FX_LIST * 2];
    private double beatMs;

    private Effector() { for (int i = 0; i < MAX_VOICES; i++) play[i] = new Play(i); }

    /* ── numbers ── */

    private static double jsMod(double a, double n) { return a - floor(a / n) * n; }
    private static int imod(int a, int n) { int r = a % n; return r < 0 ? r + n : r; }

    private static int mix(int h, int x) {
        h = (h ^ x) * 0x85ebca6b;
        h ^= h >>> 13;
        h *= 0xc2b2ae35;
        return h ^ (h >>> 16);
    }

    /** A throw, 0…1: a function of its place, so that a phrase thrown can be
     *  heard again, shown, and written in. */
    private static double rnd(int seed, int turn, int row, int col) {
        int h = mix(mix(mix(mix(0x9e3779b9, seed), turn), row), col);
        return (h & 0xffffffffL) / 4294967296.0;
    }

    /** A wandering value, -1…1: a new aim every fourth step, and the steps
     *  between on the way there. */
    private static double wander(int seed, int n, int col) {
        double a = rnd(seed, n >>> 2, 0xffff, col) * 2.0 - 1.0, b = rnd(seed, (n >>> 2) + 1, 0xffff, col) * 2.0 - 1.0;
        return a + (b - a) * ((n & 3) / 4.0);
    }

    private static double curve(int f, double x, double g) {
        x = dclamp(x, 0.0, 1.0);
        switch (f) {
        case 1: return g == 1.0 || g <= 0.0 ? x : (js_pow(g, x) - 1.0) / (g - 1.0);
        case 2: return js_pow(x, g);
        case 3: { double s = js_sin(0.5 * 3.141592653589793 * x); return js_pow(s * s, g); }
        default: return x;
        }
    }

    /** The phrase's own speeding up (below 0) or slowing down, 0…1 to 0…1. */
    private static double bend(double bend, double x) {
        if (fabs(bend) < 1.0) return x;
        return (js_exp((bend / 40.0) * x) - 1.0) / (js_exp(bend / 40.0) - 1.0);
    }

    /* ── the scale an effector was written in ── */

    private static int degreeOf(Def d, double note) {
        double rel = note - ANCHOR, best = 1e300;
        int period = (int) floor(rel / d.period), index = 0;
        double in = rel - period * d.period;
        for (int i = 0; i < d.nDegrees; i++) {
            double x = fabs(d.degree[i] - in);
            if (x < best) { best = x; index = i; }
        }
        if (d.period - in < best) { index = 0; period++; }
        return period * d.nDegrees + index;
    }

    private static double degreeNote(Def d, int n) {
        int k = (int) floor((double) n / d.nDegrees);
        return ANCHOR + k * d.period + d.degree[n - k * d.nDegrees];
    }

    /** `n` degrees on, whatever the note is out of tune by staying with it. */
    private static double shift(Def d, double note, int n) {
        if (n == 0) return note;
        if (d.nDegrees == 0) return note + n / 16.0;
        int at = degreeOf(d, note);
        return note + degreeNote(d, at + n) - degreeNote(d, at);
    }

    private static double snap(Def d, double note) {
        return d.nDegrees == 0 ? note : degreeNote(d, degreeOf(d, note));
    }

    /* ── the section ── */

    private static int rd8(byte[] b, int o) { return b[o] & 0xff; }
    private static int rd16(byte[] b, int o) { return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8); }
    private static int rds16(byte[] b, int o) { return (short) rd16(b, o); }
    private static int rds32(byte[] b, int o) { return rd16(b, o) | (rd16(b, o + 2) << 16); }
    private static long rd32(byte[] b, int o) { return rds32(b, o) & 0xffffffffL; }
    private static double rdfix(byte[] b, int o) { return rds32(b, o) / 65536.0; }

    /** A table's Note, as stored: 0…$EF a note of the chord. */
    private static int noteCode(int b) {
        switch (b) {
        case 0xff: return N_ALL;
        case 0xfe: return N_TIE;
        case 0xfd: return N_REST;
        case 0xfc: return N_ORDER;
        case 0xfb: return N_OWN;
        default: return b;
        }
    }

    /* ── the blocks of an entry ──
     *
     * Each is given its payload, b[s … s+n) whole and no shorter than its
     * LEAST, the four common bytes included. False: something in it this engine
     * does not know, or a size that is not what its counts say. */

    private static boolean readScale(Def d, byte[] b, int s, int n) {
        d.nDegrees = rd16(b, s + 8);
        if (rd32(b, s + 4) != 0) d.period = rd32(b, s + 4) / 16.0;
        if (rd16(b, s + 10) != 0 || n != 12 + 4 * d.nDegrees) return false;
        d.degree = new double[d.nDegrees];
        for (int i = 0; i < d.nDegrees; i++) d.degree[i] = rd32(b, s + 12 + 4 * i) / 16.0;
        return true;
    }

    private static boolean readArgs(Def d, byte[] b, int s, int n) {
        int count = rd8(b, s + 5);
        d.alloc = rd8(b, s + 4);
        if (d.alloc > 4 || count > 4 || rd16(b, s + 6) != 0 || n != 8 + 40 * count) return false;
        for (int i = 0; i < count; i++) {
            int p = s + 8 + 40 * i;
            Mod m = d.mod[i];
            if ((b[p + 4] & ~1) != 0 || rd8(b, p + 5) > 3 || rd8(b, p + 6) > 3 || b[p + 7] != 0) return false;
            m.target = rds32(b, p);         /* …and which one of its kind, above */
            d.inverse |= b[p + 4] << i;
            m.f = b[p + 5];
            m.df = b[p + 6];
            m.g = rd32(b, p + 8) / 65536.0;
            m.start = rdfix(b, p + 12); m.end = rdfix(b, p + 16); m.from = rdfix(b, p + 20); m.to = rdfix(b, p + 24);
            m.dg = rd32(b, p + 28) / 65536.0;
            m.hold = rd32(b, p + 32) / 65536.0; m.over = rd32(b, p + 36) / 65536.0;
        }
        return true;
    }

    private static boolean readChord(Def d, byte[] b, int s, int n) {
        int o = 8;
        d.strum = rd8(b, s + 4);
        if (rd16(b, s + 6) != 0) return false;
        d.nChords = rd8(b, s + 5);
        d.chord = new Chord[d.nChords];
        for (int i = 0; i < d.nChords; i++) {
            Chord c = d.chord[i] = new Chord();
            if (o + 8 > n || rd8(b, s + o) > 2 || rd8(b, s + o + 1) > FX_NOTES) return false;
            c.scope = b[s + o];
            c.n = b[s + o + 1];
            c.degree = rd16(b, s + o + 2);
            c.pitch = rd32(b, s + o + 4) / 16.0;
            o += 8;
            if (o + 12 * c.n > n) return false;
            for (int k = 0; k < c.n; k++, o += 12) {
                ChordNote t = c.note[k] = new ChordNote();
                int at = s + o;
                if ((b[at] & ~3) != 0 || rd8(b, at + 1) > 3) return false;
                t.on = (b[at] & 1) != 0;
                t.degrees = (b[at] & 2) != 0;
                t.oct = b[at + 2];
                t.vol = rd8(b, at + 3);
                t.value = t.degrees ? rds32(b, at + 4) : rds32(b, at + 4) / 16.0;
            }
        }
        return o == n;
    }

    /** `count` typed rows: the even steps' (layers 0), or the beats of `layers`. */
    private static boolean readRows(Def d, byte[] b, int s, int count, int layers) {
        d.cell = java.util.Arrays.copyOf(d.cell, d.nCells + count);
        for (int i = 0; i < count; i++, s += 16) {
            TypedCell c = d.cell[d.nCells] = new TypedCell();
            int row = rd8(b, s), step = rd8(b, s + 1);
            c.mask = rd16(b, s + 2);
            if (row >= imax(layers, 1) || step >= (layers > 0 ? FX_BEATS : FX_STEPS) || (c.mask >> 10) != 0 ||
                b[s + 15] != 0) return false;
            if ((c.mask >> C_NOTE & 1) != 0 && rd8(b, s + 4) >= 0xf0 && rd8(b, s + 4) < 0xfd) return false;
            c.note = noteCode(rd8(b, s + 4));
            c.oct = b[s + 5];
            c.deg = b[s + 6];
            c.vol = rd8(b, s + 7);
            c.pan = rd8(b, s + 8);
            c.gate = iclamp(rd8(b, s + 9), 1, 100);
            c.late = b[s + 10];
            c.chance = imin(rd8(b, s + 11), 100);
            c.cents = rds16(b, s + 12);
            c.thrown = imin(rd8(b, s + 14), 100);
            short[] at = layers > 0 ? d.poly[row] : d.even;
            if (layers == 0 && c.mask != 0) d.lastTyped = imax(d.lastTyped, step + 1);
            if (at[step] < 0 && c.mask != 0) at[step] = (short) d.nCells;
            d.nCells++;
        }
        return true;
    }

    private static boolean readSteps(Def d, byte[] b, int s, int n) {
        int count = rd16(b, s + 20);
        if (rd8(b, s + 4) >= ORDERS || rd8(b, s + 14) > U_MS || rd8(b, s + 16) > 3 || rd8(b, s + 18) > 3 ||
            rd16(b, s + 22) != 0 || n != 24 + 16 * count) return false;
        d.order = b[s + 4];
        d.octaves = iclamp(rd8(b, s + 5), 1, 4);
        d.len = imin(rd8(b, s + 6), FX_STEPS);
        d.gate = iclamp(rd8(b, s + 7), 1, 100);
        d.swing = rd16(b, s + 8) / 65536.0;
        d.num[0] = imax(rd16(b, s + 10), 1);
        d.den[0] = imax(rd16(b, s + 12), 1);
        d.unit[0] = b[s + 14];
        d.bend = iclamp(b[s + 15], -100, 100);
        d.volShape = b[s + 16];
        d.volDepth = imin(rd8(b, s + 17), 100);
        d.panShape = b[s + 18];
        d.panWidth = imin(rd8(b, s + 19), 100);
        return readRows(d, b, s + 24, count, 0);
    }

    private static boolean readPoly(Def d, byte[] b, int s, int n) {
        int layers = rd8(b, s + 5), count = rd16(b, s + 10);
        if (rd8(b, s + 4) > U_MS || layers > FX_LAYERS || n != 12 + 20 * layers + 16 * count) return false;
        d.unit[1] = b[s + 4];
        d.nLayers = layers;
        d.num[1] = imax(rd16(b, s + 6), 1);
        d.den[1] = imax(rd16(b, s + 8), 1);
        for (int i = 0; i < layers; i++) {
            int p = s + 12 + 20 * i, plays = rd8(b, p + 4);
            Layer l = d.layer[i];
            if ((b[p] & ~1) != 0 || (plays >= 0xf0 && plays < 0xfb)) return false;
            l.on = b[p] != 0;
            l.beats = iclamp(rd8(b, p + 1), 1, FX_BEATS);
            l.hits = iclamp(rd8(b, p + 2), 0, l.beats);
            l.turn = rd8(b, p + 3);
            l.plays = noteCode(plays);
            l.oct = b[p + 5];
            l.vol = rd8(b, p + 6);
            l.pan = rd8(b, p + 7);
            l.swing = rd16(b, p + 8) / 65536.0;
            l.late = b[p + 10];
            l.drift = b[p + 11];
            l.marked = rds32(b, p + 12);
            l.marks = rds32(b, p + 16);
        }
        return readRows(d, b, s + 12 + 20 * layers, count, FX_LAYERS);
    }

    private static boolean readDice(Def d, byte[] b, int s, int n) {
        if (n != 28 || b[s + 5] != 0 || rd16(b, s + 6) != 0) return false;
        d.chance = imin(rd8(b, s + 4), 100);
        d.seed = rds32(b, s + 8);
        for (int i = 0; i < 8; i++) d.by[i] = rd16(b, s + 12 + 2 * i);
        return true;
    }

    private static boolean readEcho(Def d, byte[] b, int s, int n) {
        if (n != 16 || rd8(b, s + 7) > U_MS || rd16(b, s + 14) != 0) return false;
        d.thrown = imin(rd8(b, s + 4), 100);
        d.repeats = imin(rd8(b, s + 5), 32);
        d.fall = imin(rd8(b, s + 6), 100);
        d.echoUnit = b[s + 7];
        d.echoNum = imax(rd16(b, s + 8), 1);
        d.echoDen = imax(rd16(b, s + 10), 1);
        d.echoPitch = rds16(b, s + 12);
        return true;
    }

    private static boolean readBlock(int which, Def d, byte[] b, int s, int n) {
        switch (which) {
        case 1: return readScale(d, b, s, n);
        case 2: return readArgs(d, b, s, n);
        case 3: return readChord(d, b, s, n);
        case 4: return readSteps(d, b, s, n);
        case 5: return readPoly(d, b, s, n);
        case 6: return readDice(d, b, s, n);
        case 7: return readEcho(d, b, s, n);
        default: return true;               /* the name */
        }
    }

    /* The blocks this engine knows, all of version 0: what each of its flags is
     * here (0: reserved), and its least size. */
    private static final String[] BLOCK_NAME = { "name", "scal", "args", "chrd", "step", "poly", "dice", "echo" };
    private static final int[][] BLOCK_FLAG = {
        { 0, 0, 0 }, { 0, 0, 0 }, { 0, 0, 0 }, { F_CHORD, F_KEEP, 0 }, { F_STEPS, F_LOOP, F_TICKS }, { F_POLY, 0, 0 },
        { F_DICE, F_WANDER, F_AGAIN }, { F_ECHO, F_PINGPONG, 0 },
    };
    private static final int[] BLOCK_LEAST = { 4, 12, 8, 8, 24, 12, 28, 16 };

    private static int blockNamed(byte[] b, int o) {
        for (int i = 0; i < BLOCK_NAME.length; i++) {
            int k = 0;
            while (k < 4 && b[o + k] == BLOCK_NAME[i].charAt(k)) k++;
            if (k == 4) return i;
        }
        return -1;
    }

    /** One entry, b[s … s+len) whole; null: its letter plays as one without an
     *  effector. A block that is not there is one switched off. */
    private static Def readDef(byte[] b, int s, int len) {
        Def d = new Def();
        int seen = 0;
        if (rd8(b, s + 4) != FX_VERSION || b[s + 6] != 0 || b[s + 7] != 0) return null;
        for (int o = FX_HEAD; o < len;) {
            int at = s + o + 8;
            if (len - o < 12) return null;
            long size = rd32(b, s + o + 4);
            if (size < 4 || size > len - o - 8) return null;
            int n = (int) size, i = blockNamed(b, s + o);
            o += 8 + n;
            if (i >= 0) {
                if ((seen >> i & 1) != 0) return null;              /* two of one name */
                seen |= 1 << i;
            }
            if (i < 0 || b[at] != 0) {      /* not known: may it be passed over? */
                if ((b[at + 1] & 1) != 0) return null;
                continue;
            }
            if ((b[at + 1] & ~1) != 0 || n < BLOCK_LEAST[i]) return null;
            for (int k = 0; k < 16; k++) if ((rd16(b, at + 2) >> k & 1) != 0) {
                if (k >= 3 || BLOCK_FLAG[i][k] == 0) return null;
                d.flags |= BLOCK_FLAG[i][k];
            }
            if (!readBlock(i, d, b, at, n)) return null;
        }
        return d;
    }

    /** Install the whole `PEfc` payload b[off … off+len) (len 0 = none). An entry
     *  with anything in it this engine must know and does not is passed over by
     *  its size; a second one for a letter is ignored. (The C's keeps a note
     *  going whose effector is edited while it sounds; here every song is loaded
     *  stopped.) */
    static void set(Engine e, byte[] b, int off, int len) {
        Effector fx = e.fx;
        int n = 0;
        if (len < 8 && fx == null) return;
        if (fx == null) fx = e.fx = new Effector();
        java.util.Arrays.fill(fx.def, null);
        for (int o = 0; o + 8 <= len;) {
            long size = rd32(b, off + o);
            int sym = rd8(b, off + o + 5) - 'a';
            if (size < 8 || size > len - o) break;
            if (sym >= 0 && sym < FX_DEFS && fx.def[sym] == null) {
                fx.def[sym] = readDef(b, off + o, (int) size);
                if (fx.def[sym] != null) n++;
            }
            o += (int) size;
        }
        if (n > 0) return;
        for (int i = 0; i < MAX_VOICES; i++) if (e.voices[i].fxKey) return;     /* a key to see out */
        if (fx.nPend == 0) e.fx = null;
    }

    /* ── the controls ── */

    private static final int[][] WIDTH = { { 4, 0, 0, 0 }, { 3, 1, 0, 0 }, { 2, 2, 0, 0 }, { 2, 1, 1, 0 }, { 1, 1, 1, 1 } };
    private static final int[] CONTROLS = { 1, 2, 2, 3, 4 };

    /** An argument's digits, shared out: $AAAA, $AAAB, $AABB, $AABC or $ABCD. */
    private static void digits(Def d, int arg, double[] v) {
        int left = 16;
        for (int i = 0; i < 4; i++) {
            int bits = 4 * WIDTH[d.alloc][i], max = (1 << bits) - 1;
            left -= bits;
            v[i] = bits == 0 ? 0.0 : ((arg >> left) & max) / (double) max;
            if (bits != 0 && (d.inverse >> i & 1) != 0) v[i] = 1.0 - v[i];
        }
    }

    /** `base` as the controls of `d` that name `target` leave it: along the curve
     *  to its own value, and back towards `base` as the decay runs. */
    private static double moved(Def d, Act act, int target, double base) {
        double was = base;
        if (act == null) return base;
        for (int i = 0; i < CONTROLS[d.alloc]; i++) {
            Mod m = d.mod[i];
            if (m.target != target) continue;
            double x = m.end != m.start ? (act.v[i] - m.start) / (m.end - m.start) : act.v[i] >= m.start ? 1.0 : 0.0;
            double to = m.from + (m.to - m.from) * curve(m.f, x, m.g);
            double gone = m.over > 0.0 ? curve(m.df, (dmax(0.0, act.age) - m.hold) / m.over, m.dg) : 0.0;
            base = was + (to - was) * (1.0 - gone);
        }
        return base;
    }

    /** A knob of the note's player, moved. */
    private double knob(Play p, int target, double base) { return moved(def[p.def], p.actOf(p.def), target, base); }
    private int knobInt(Play p, int target, int base, int lo, int hi) {
        return iclamp((int) js_round(knob(p, target, base)), lo, hi);
    }

    /** What the commands in force make of the whole note, once a tick. */
    private void moveNote(Play p) {
        p.pitch = p.pan = p.cut = p.res = 0.0;
        p.gain = 1.0;
        for (int i = 0; i < p.nAct; i++) {
            Act a = p.act[i];
            Def d = def[a.def];
            p.pitch += moved(d, a, T_PITCH, 0.0) * 4096.0 / 1200.0;
            p.gain *= dmax(0.0, moved(d, a, T_VOLUME, 100.0)) / 100.0;
            p.pan += moved(d, a, T_PAN, 0.0);
            p.cut += moved(d, a, T_CUTOFF, 0.0);
            p.res += moved(d, a, T_RESONANCE, 0.0);
        }
    }

    double pitch(int vi) { return play[vi].nAct > 0 ? play[vi].pitch : 0.0; }
    double gain(int vi) { return play[vi].nAct > 0 ? play[vi].gain : 1.0; }

    /** The filter and the pan of voice v, where it is part of a lane's note; any
     *  other keeps what its note left it. True when there is something of either. */
    static boolean voice(Engine e, Voice v) {
        if (e.fx != null && !v.fmOperator) {
            Play p = null;
            if (v.lane >= 0) p = e.fx.play[v.lane];
            else if (v.isLayerChild && v.sourceChannel >= 0 && v.sourceChannel < MAX_VOICES) p = e.fx.play[v.sourceChannel];
            if (p != null) {
                boolean any = p.nAct > 0;
                v.fxPan = any ? p.pan : 0.0;
                v.fxCut = any ? (int) js_round(p.cut) : 0;
                v.fxRes = any ? (int) js_round(p.res) : 0;
            }
        }
        return v.fxPan != 0.0 || v.fxCut != 0 || v.fxRes != 0;
    }

    /* ── the phrase ── */

    private static Chord chordFor(Def d, double key) {
        Chord every = null, degree = null;
        int at = d.nDegrees > 0 ? imod(degreeOf(d, key), d.nDegrees) : -1;
        for (int i = 0; i < d.nChords; i++) {
            Chord c = d.chord[i];
            if (c.scope == 2 && fabs(c.pitch - key) < 0.5) return c;
            if (c.scope == 1 && c.degree == at && degree == null) degree = c;
            if (c.scope == 0 && every == null) every = c;
        }
        return degree != null ? degree : every;
    }

    /** The chord on the key: its notes' places against it, low to high, and the
     *  order they were written in. */
    private void members(Play p) {
        Def d = def[p.def];
        Chord c = (d.flags & F_CHORD) != 0 ? chordFor(d, p.from) : null;
        int[] from = new int[FX_NOTES];
        int n = 0;
        if (c != null) for (int i = 0; i < c.n; i++) {
            ChordNote t = c.note[i];
            if (!t.on) continue;
            double u = t.degrees ? shift(d, p.from, (int) t.value) - p.from : t.value;
            u += t.oct * 4096.0;
            if ((d.flags & F_KEEP) != 0) u = snap(d, p.from + u) - snap(d, p.from);
            int k = n;
            for (; k > 0 && p.off[k - 1] > u; k--) {
                p.off[k] = p.off[k - 1]; p.offVol[k] = p.offVol[k - 1]; from[k] = from[k - 1];
            }
            p.off[k] = u; p.offVol[k] = t.vol; from[k] = n++;
        }
        if (n == 0) { p.off[0] = 0.0; p.offVol[0] = 255; from[0] = 0; n = 1; }
        for (int i = 0; i < n; i++) p.listed[from[i]] = i;
        p.nOff = n;
        /* An inversion lifts the lowest notes an octave each. */
        for (int inv = knobInt(p, T_INVERSION, 0, 0, FX_NOTES); inv > 0; inv--) {
            double u = p.off[0] + 4096.0;
            int v = p.offVol[0], was = 0, k = 0;
            for (; k + 1 < n && p.off[k + 1] <= u; k++) { p.off[k] = p.off[k + 1]; p.offVol[k] = p.offVol[k + 1]; }
            p.off[k] = u; p.offVol[k] = v;
            for (int i = 0; i < n; i++) {
                int at = p.listed[i];
                p.listed[i] = at == was ? k : at <= k ? at - 1 : at;
            }
        }
    }

    /** What the Order and Octaves knobs say: a chord note and an octave a step,
     *  into `list`; how many. */
    private int orderList(Play p, int turn) {
        Def d = def[p.def];
        int[] out = list;
        int order = knobInt(p, T_ORDER, d.order, 0, ORDERS - 1), octaves = knobInt(p, T_OCTAVES, d.octaves, 1, 4);
        int n = p.nOff, total = n * octaves, count = 0;
        if (order == O_ALL || order == O_HELD) {
            int len = order == O_ALL ? octaves : 8;
            for (int i = 0; i < len; i++) { out[2 * i] = N_ALL; out[2 * i + 1] = order == O_ALL ? i : 0; }
            return len;
        }
        for (; count < total; count++) {
            int k = order == O_DOWN ? total - 1 - count : count;
            out[2 * count] = order == O_LISTED ? p.listed[k % n] : k % n;
            out[2 * count + 1] = k / n;
        }
        if (order == O_UPDOWN) for (int i = total - 2; i > 0; i--, count++) {
            out[2 * count] = out[2 * i];
            out[2 * count + 1] = out[2 * i + 1];
        }
        if (order == O_RANDOM) for (int i = total - 1; i > 0; i--) {
            int j = (int) floor(rnd(d.seed, turn, i, 16) * (i + 1));
            for (int c = 0; c < 2; c++) { int t = out[2 * i + c]; out[2 * i + c] = out[2 * j + c]; out[2 * j + c] = t; }
        }
        return count;
    }

    /** Is beat i of a layer struck: as it was marked, else `hits` spread over the
     *  beats as evenly as they go, turned round. */
    private static boolean beatStruck(Layer l, int i) {
        if ((l.marked >>> i & 1) != 0) return (l.marks >>> i & 1) != 0;
        return imod((i - l.turn) * l.hits, l.beats) < l.hits;
    }

    /** A cycle's whole length in ticks, at the speed of the moment. */
    private double cycleTicks(Engine e, Play p) {
        Def d = def[p.def];
        int poly = (d.flags & F_POLY) != 0 ? 1 : 0;
        double t = d.num[poly] / (double) d.den[poly], speed = knob(p, T_SPEED, 100.0) / 100.0;
        if (poly == 0) t *= p.nRows;
        if (d.unit[poly] == U_ROWS) t *= e.tickRate + e.finePatternDelayExtra;
        else if (d.unit[poly] == U_MS) t = t / 1000.0 / (2.5 / e.bpm);
        /* No faster than four strikes a tick a line. */
        return dmax(t / dclamp(speed, 0.01, 100.0), 0.25 * imax(p.nRows, 1));
    }

    private static double driftOf(Def d, int i) {
        return (d.flags & F_POLY) != 0 ? d.layer[i].drift / 100.0 / d.layer[i].beats : 0.0;
    }

    /** When row `n` of line i comes on its `loop`th time round, as a phase. A
     *  drifting layer's cycle is that much longer. */
    private double rowAt(Play p, int i, int n, int loop) {
        Def d = def[p.def];
        if ((d.flags & F_STEPS) == 0) return 0.0;
        Hit h = p.hit[p.lineHit[i][n]];
        double drift = driftOf(d, i), late = rowOf(p, h, loop).late, beat = rowBeat(p, h);
        return dmax(0.0, loop * (1.0 + drift) + beat + beatMs * late / 100.0);
    }

    /** The first row of line i still to come at phase `at`. */
    private void seek(Play p, int i, double at, boolean restart) {
        Line l = p.line[i];
        l.nAhead = l.nextHit = l.nextLoop = 0;
        if (restart || l.nHits == 0) return;
        l.nextLoop = (int) dmax(0.0, floor(at / (1.0 + driftOf(def[p.def], i))) - 1.0);
        for (int guard = 0; guard < 4 * l.nHits && rowAt(p, i, l.nextHit, l.nextLoop) <= at + FX_EPS; guard++) {
            if (++l.nextHit == l.nHits) { l.nextHit = 0; l.nextLoop++; }
        }
    }

    /** Lay the cycle out: the chord, the rows, whose line each is on. `restart`:
     *  from its beginning; else it goes on from the place it had. */
    private void build(Engine e, Play p, boolean restart) {
        Def d = def[p.def];
        double at = p.pos;
        int n = 0, shared = 0, wasRows = p.nRows, wasLines = p.nLines;
        boolean poly = (d.flags & F_POLY) != 0;
        int[] own = new int[FX_LAYERS];
        p.from = shift(d, p.note, knobInt(p, T_DEGREES, 0, -999, 999)) + knobInt(p, T_OCTAVE, 0, -8, 8) * d.period;
        members(p);
        p.nLines = 1;
        if ((d.flags & F_STEPS) == 0) {
            p.hit[0] = new Hit(0, 0);
            n = 1;
        } else if (poly) {
            p.nLines = imax(d.nLayers, 1);
            for (int i = 0; i < d.nLayers; i++) for (int k = 0; d.layer[i].on && k < d.layer[i].beats; k++) {
                if (!beatStruck(d.layer[i], k)) continue;
                /* In time, and layer by layer where they fall together. */
                int j = n;
                for (; j > 0 && p.hit[j - 1].i * d.layer[i].beats > k * d.layer[p.hit[j - 1].line].beats; j--) p.hit[j] = p.hit[j - 1];
                p.hit[j] = new Hit(i, k);
                n++;
            }
        } else {
            int len = d.len > 0 ? d.len : imax(orderList(p, 0), d.lastTyped);
            for (n = 0; n < imin(len, FX_STEPS); n++) p.hit[n] = new Hit(0, n);
        }
        p.nRows = n;
        for (int i = 0; i < FX_LAYERS; i++) p.line[i].nHits = 0;
        for (int i = 0; i < n; i++) {
            Hit h = p.hit[i];
            Line l = p.line[h.line];
            h.n = i;
            h.own = own[h.line]++;
            h.shared = poly && d.layer[h.line].plays == N_ORDER ? shared++ : 0;
            p.lineHit[h.line][l.nHits++] = (short) i;
        }
        for (int i = p.nLines; i < FX_LAYERS; i++) if (p.line[i].serial != 0) letGo(e, p.vi, i);
        /* A new argument changes what the coming rows play, not which they are. */
        boolean same = n == wasRows && p.nLines == wasLines;
        if (restart) p.pos = at = 0.0;
        for (int i = 0; i < p.nLines; i++) {
            if (restart) { p.line[i].serial = 0; p.line[i].endAt = FX_OPEN; }
            if (restart || !same) seek(p, i, at, restart);
        }
    }

    /** Where row h stands in a cycle, 0…1, and (`beatMs`) how much of it is its own. */
    private double rowBeat(Play p, Hit h) {
        Def d = def[p.def];
        double bend = dclamp(knob(p, T_BEND, d.bend), -100.0, 100.0);
        int beats = (d.flags & F_POLY) != 0 ? d.layer[h.line].beats : imax(p.nRows, 1);
        double beat = bend(bend, h.i / (double) beats);
        beatMs = bend(bend, (h.i + 1) / (double) beats) - beat;
        return beat;
    }

    /** `q` thrown by `by`: off the end of its scale it comes back in, so that at
     *  full volume every throw still counts. */
    private static double folded(double q, double by, double lo, double hi) {
        q += by;
        return q > hi ? 2.0 * hi - q : q < lo ? 2.0 * lo - q : q;
    }

    /** Row h of the cycle's `loop`th time round: what the knobs say, moved by the
     *  dice, under what is typed. A typed cell is exact: no knob and no throw
     *  moves it, and a note typed in is not thrown out unless its chance is typed
     *  too. */
    private RowOut rowOf(Play p, Hit h, int loop) {
        RowOut r = new RowOut();
        Def d = def[p.def];
        boolean poly = (d.flags & F_POLY) != 0, dice = (d.flags & F_DICE) != 0;
        Layer l = poly ? d.layer[h.line] : null;
        int typedAt = poly ? d.poly[h.line][h.i] : d.even[h.i];
        TypedCell t = typedAt >= 0 ? d.cell[typedAt] : null;
        int mask = t != null ? t.mask : 0, order = knobInt(p, T_ORDER, d.order, 0, ORDERS - 1);
        int turn = dice && (d.flags & F_AGAIN) != 0 ? p.key * 65536 + loop : 0;
        int id = poly ? h.line * 32 + h.i : h.i;
        double x = poly ? h.i / (double) l.beats : h.i / (double) p.nRows;

        int len = orderList(p, turn);
        if (!poly || l.plays == N_ORDER || l.plays == N_OWN) {
            int at = !poly ? h.i : l.plays == N_ORDER ? h.shared : h.own;
            r.note = list[2 * (at % len)];
            r.oct = (poly ? l.oct : 0) + list[2 * (at % len) + 1];
            if (order == O_HELD && (loop > 0 || at > 0)) r.note = N_TIE;
        } else {
            r.note = l.plays;
            r.oct = l.oct;
        }
        if ((mask >> C_NOTE & 1) != 0) { r.note = t.note; r.oct = 0; }
        boolean tie = r.note == N_TIE;

        r.gate = dclamp(knob(p, T_GATE, d.gate), 1.0, 100.0);
        r.chance = dice && (mask >> C_NOTE & 1) == 0 ? dclamp(knob(p, T_CHANCE, d.chance), 0.0, 100.0) : 100.0;
        r.thrown = (d.flags & F_ECHO) != 0 ? dclamp(knob(p, T_THROW, d.thrown), 0.0, 100.0) : 0.0;
        double depth = dclamp(knob(p, T_VOLDEPTH, d.volDepth), 0.0, 100.0) / 100.0;
        double width = dclamp(knob(p, T_PANWIDTH, d.panWidth), 0.0, 100.0) * 1.27;
        double vol = d.volShape == 1 ? 1.0 - x : d.volShape == 2 ? x : d.volShape == 3 ? h.i % 2 : 0.0;
        double pan = d.panShape == 1 ? (h.i % 2 != 0 ? 1.0 : -1.0) : d.panShape == 2 ? 2.0 * x - 1.0
            : d.panShape == 3 ? 1.0 - fabs(4.0 * jsMod(x + 0.25, 1.0) - 2.0) : 0.0;
        vol = (poly ? l.vol : 255) * (1.0 - depth * vol);
        pan = (poly ? l.pan : 128) + width * pan;
        double swing = dclamp(knob(p, T_SWING, (poly ? l.swing : d.swing) * 100.0), 0.0, 99.0) / 50.0 - 1.0;
        /* Swing belongs to the beat: an odd phrase swings the other way next time. */
        r.late = poly ? (h.i % 2 != 0 ? swing * 100.0 : 0.0) + l.late
                      : ((loop * p.nRows + h.i) & 1) != 0 ? swing * 100.0 : 0.0;

        double amount = dice ? dmax(0.0, knob(p, T_DICE, 100.0)) / 100.0 : 0.0;
        if (amount > 0.0) {
            int n = turn * p.nRows + h.n;
            boolean ofChord = r.note >= 0;  /* (below 0 a note thrown under the chord, not a rest) */
            for (int i = 0; i < 8; i++) {
                double by = d.by[i] * amount;
                if (by == 0.0) continue;
                double v = (d.flags & F_WANDER) != 0 ? wander(d.seed, n, i) : rnd(d.seed, turn, id, i) * 2.0 - 1.0;
                switch (i) {
                case C_NOTE: if (ofChord) r.note += (int) js_round(v * (by + 0.499)); break;
                case C_OCT: r.oct += (int) js_round(v * (by + 0.499)); break;
                case C_DEG: r.deg += (int) js_round(v * (by + 0.499)); break;
                case C_CENTS: r.cents += v * by; break;
                case C_VOL: vol = folded(vol, v * by, 0.0, 255.0); break;
                case C_PAN: pan = folded(pan, v * by, 0.0, 255.0); break;
                case C_GATE: r.gate = folded(r.gate, v * by, 1.0, 100.0); break;
                default: r.late = folded(r.late, v * by, -90.0, 95.0); break;
                }
            }
            /* Thrown off the chord's end: the same notes an octave on. */
            if (ofChord && d.by[C_NOTE] != 0 && (mask >> C_NOTE & 1) == 0) {
                int k = (int) floor((double) r.note / p.nOff);
                r.oct += k;
                r.note -= k * p.nOff;
            }
        }
        r.vol = dclamp(js_round(vol), 0.0, 255.0);
        r.pan = dclamp(js_round(pan), 0.0, 255.0);
        r.gate = dclamp(r.gate, 1.0, 100.0);
        r.late = dclamp(r.late, -90.0, 95.0);
        /* A held step moves the volume and the pan only where something says so. */
        if (tie && d.volShape == 0 && !(amount > 0.0 && d.by[C_VOL] != 0)) r.vol = -1.0;
        if (tie && d.panShape == 0 && !(amount > 0.0 && d.by[C_PAN] != 0)) r.pan = -1.0;
        if (t != null) {
            if ((mask >> C_NOTE & 1) != 0) r.note = t.note;
            if ((mask >> C_OCT & 1) != 0) r.oct = t.oct;
            if ((mask >> C_DEG & 1) != 0) r.deg = t.deg;
            if ((mask >> C_CENTS & 1) != 0) r.cents = t.cents;
            if ((mask >> C_VOL & 1) != 0) r.vol = t.vol;
            if ((mask >> C_PAN & 1) != 0) r.pan = t.pan;
            if ((mask >> C_GATE & 1) != 0) r.gate = t.gate;
            if ((mask >> C_LATE & 1) != 0) r.late = t.late;
            if ((mask >> C_CHANCE & 1) != 0) r.chance = t.chance;
            if ((mask >> C_THROW & 1) != 0) r.thrown = t.thrown;
        }
        r.out = dice && r.chance < 100.0 && rnd(d.seed, turn, id, 40) * 100.0 >= r.chance;
        return r;
    }

    /* ── striking ── */

    private void pend(int kind, int vi, int line, int inst, int serial, double at, double note, double frac, double pan,
                      double dur) {
        if (nPend >= FX_PENDING) return;
        if (nPend == pend.length) pend = java.util.Arrays.copyOf(pend, nPend * 2);
        Pend x = new Pend();
        x.kind = kind; x.vi = vi; x.line = line; x.inst = inst; x.serial = serial;
        x.at = at; x.note = note; x.frac = frac; x.pan = pan; x.dur = dur;
        pend[nPend++] = x;
    }

    private static boolean ofLine(Voice b, int vi, int line) {
        return b.fxSerial != 0 && b.isLayerChild && !b.fmOperator && b.sourceChannel == vi && (line < 0 || b.fxLine == line);
    }

    /** An effector's note ends by its gate or with its key: a key-off — and where
     *  a key-off would change nothing (a sample with no volume envelope and no
     *  fade-out), a cut, or a gate would not be heard. */
    private static void endVoice(Engine e, Voice b) {
        if (b.keyOff || b.pedalHeld) return;
        Envelope.keyOff(e, b, false);
        if (b.pedalHeld || b.opl != null || b.psg != null || b.formant != null || b.fmRig != null) return;
        if (Envelope.playsThroughKeyOff(e, b)) return;
        if (!b.hasVolEnv && b.activeFadeoutStep == 0) Sampler.startCutRamp(e, b);
    }

    /** Line `line` of lane vi (-1: all of them) lets its note go. */
    private void letGo(Engine e, int vi, int line) {
        int n = e.bgCount;      /* a release these start comes after them */
        for (int i = 0; i < n; i++) if (ofLine(e.bg[i], vi, line)) endVoice(e, e.bg[i]);
        for (int i = 0; i < FX_LAYERS; i++) if (line < 0 || line == i) {
            play[vi].line[i].serial = 0;
            play[vi].line[i].endAt = FX_OPEN;
        }
    }

    /** What a strike throws ahead of itself: `level` of it a delay later, each
     *  repeat a part of the last. They are ghosts, and sound on after the key. */
    private void throwAhead(Engine e, int vi, Play p, double note, double frac, double pan, double level, double dur) {
        Def d = def[p.def];
        int repeats = knobInt(p, T_REPEATS, d.repeats, 0, 32);
        double fall = dclamp(knob(p, T_FALL, d.fall), 0.0, 100.0) / 100.0;
        double step = knob(p, T_ECHOPITCH, d.echoPitch) * 4096.0 / 1200.0;
        double delay = d.echoNum / (double) d.echoDen;
        if (d.echoUnit == U_ROWS) delay *= e.tickRate;
        else if (d.echoUnit == U_MS) delay = delay / 1000.0 / (2.5 / e.bpm);
        delay = dmax(delay, 0.25);
        for (int k = 1; k <= repeats; k++) {
            double at = pan;
            if ((d.flags & F_PINGPONG) != 0) at = k % 2 != 0 ? 32.0 : 224.0;
            if (level * frac < 1.0 / 512.0) break;
            pend(P_ECHO, vi, 0, e.voices[vi].laneInst, 0, delay * k, note + step * k, frac * level, at, dmin(dur, delay));
            level *= fall;
        }
    }

    /** Strike one note of lane vi's key, or an echo of it. `frac`: its volume as a
     *  part of the lane's note's; `pan` 0…255, the middle being the note's own
     *  place. */
    private void strike(Engine e, int vi, int inst, double note, double frac, double pan, int line, int serial, boolean echo) {
        Play p = play[vi];
        if (note < 0x20 || note > 0xffff) return;
        Note t = new Note();
        t.line = line;
        t.serial = serial;
        t.offset = note - p.note;
        t.frac = frac;
        t.pan = pan - 128.0;
        t.bare = p.bare;
        t.seedPan = p.seed.pan;
        t.seedElevation = p.seed.elevation;
        t.echo = echo;
        Trigger.triggerFxNote(e, vi, inst, note, t);
    }

    private int nextSerial() {
        if (++serial == 0) serial = 1;
        return serial;
    }

    /** Row `hit` of the cycle's `loop`th time round, due at phase `at`. */
    private void fire(Engine e, int vi, Play p, int hit, int loop, double at) {
        Def d = def[p.def];
        Hit h = p.hit[hit];
        Line l = p.line[h.line];
        RowOut r;
        double ms;
        int n = p.nOff;
        boolean open = false;
        if ((d.flags & F_STEPS) == 0) {     /* the chord alone, held as long as the key */
            r = new RowOut();
            r.note = N_ALL;
            r.vol = 255.0; r.pan = 128.0; r.gate = 100.0; r.chance = 100.0;
            r.thrown = (d.flags & F_ECHO) != 0 ? dclamp(knob(p, T_THROW, d.thrown), 0.0, 100.0) : 0.0;
            ms = 1.0;
            open = true;
        } else {
            int after = -1;
            r = rowOf(p, h, loop);
            rowBeat(p, h);
            ms = beatMs;
            /* Held on where a hold comes next — in time: one step may be earlier
             * than the one before it. */
            for (int k = 0; k < l.nAhead; k++) if (after < 0 || l.aheadAt[k] < l.aheadAt[after]) after = k;
            if (after >= 0) {
                RowOut q = rowOf(p, p.hit[l.aheadHit[after]], l.aheadLoop[after]);
                open = q.note == N_TIE && !q.out;
            }
        }
        if (r.note == N_TIE && !r.out) {
            if (l.serial == 0) return;
            for (int i = 0; i < e.bgCount; i++) if (ofLine(e.bg[i], vi, h.line)) Trigger.fxVoiceMoved(e, e.bg[i], r.vol, r.pan);
            l.endAt = open ? FX_OPEN : at + ms * l.gate;
            return;
        }
        if (r.note == N_REST || r.out) {
            if (l.serial != 0) letGo(e, vi, h.line);
            return;
        }
        Trigger.fxDisplace(e, vi, h.line);
        l.serial = nextSerial();
        l.struck = true;
        l.gate = r.gate / 100.0;
        l.endAt = open ? FX_OPEN : at + ms * l.gate;
        /* When in this tick it falls: what it schedules counts from there. (Below
         * 0, where it fell past the last frame of the tick before.) */
        boolean ticks = (d.flags & F_TICKS) != 0;
        double since = ticks || p.rate <= 0.0 ? 0.0 : dclamp((at - p.pos) / p.rate, -1.0, 1.0);
        /* …and how long it is to sound, in ticks: on whole ticks, till the one it ends at. */
        double dur = open || p.rate <= 0.0 ? 1e9
            : ticks ? dmax(1.0, floor((l.endAt - p.pos + FX_EPS) / p.rate + 0.5)) : ms * l.gate / p.rate;
        int strum = (d.flags & F_CHORD) != 0 ? knobInt(p, T_STRUM, d.strum, 0, 255) : 0;
        int first = r.note == N_ALL ? 0 : r.note, last = r.note == N_ALL ? n - 1 : r.note;
        for (int k = first; k <= last; k++) {
            int o = (int) floor((double) k / n);
            double note = p.from + p.off[k - o * n] + (o + r.oct) * d.period, wait = (k - first) * (double) strum;
            note = shift(d, note, r.deg) + r.cents * 4096.0 / 1200.0;
            if (note < 0x20 || note > 0xffff) continue;
            double frac = r.vol / 255.0 * p.offVol[k - o * n] / 255.0;
            if (wait > 0.0) {
                /* (With a sixteenth of a tick to sound in, or not at all.) */
                if (dur - wait > 0.0625) pend(P_STRUM, vi, h.line, 0, l.serial, since + wait, note, frac, r.pan, 0.0);
            } else {
                strike(e, vi, e.voices[vi].laneInst, note, frac, r.pan, h.line, l.serial, false);
            }
            if (r.thrown > 0.0 && (d.flags & F_ECHO) != 0) {
                int from = nPend;
                throwAhead(e, vi, p, note, frac, r.pan, r.thrown / 100.0, dur);
                for (; from < nPend; from++) pend[from].at += since + wait;
            }
        }
    }

    /** Keep the coming rows of a line in sight. */
    private void lookAhead(Play p, int i) {
        Def d = def[p.def];
        Line l = p.line[i];
        while (l.nAhead < FX_AHEAD && l.nHits > 0) {
            int a = l.nAhead;
            if (l.nextHit >= l.nHits) { l.nextHit = 0; l.nextLoop++; }
            if (l.nextLoop > 0 && ((d.flags & F_LOOP) == 0 || (d.flags & F_STEPS) == 0)) return;
            l.aheadHit[a] = p.lineHit[i][l.nextHit];
            l.aheadLoop[a] = l.nextLoop;
            l.aheadAt[a] = rowAt(p, i, l.nextHit++, l.nextLoop);
            l.nAhead++;
        }
    }

    /** What is due on lane vi's key by phase `at`: rows in their order, and before
     *  any row what comes first: the end of a note, or a strummed one, though both
     *  fall on one frame. */
    private void runPlay(Engine e, int vi, Play p, double at) {
        boolean ticks = (def[p.def].flags & F_TICKS) != 0;
        for (int i = 0; i < p.nLines; i++) {
            Line l = p.line[i];
            l.struck = false;
            for (int guard = 0; guard < 256; guard++) {
                int best = -1;
                lookAhead(p, i);
                for (int k = 0; k < l.nAhead; k++) if (best < 0 || l.aheadAt[k] < l.aheadAt[best]) best = k;
                if (l.serial != 0 && !(ticks && l.struck) && l.endAt < at &&
                    (best < 0 || l.endAt < l.aheadAt[best] - FX_EPS)) {
                    letGo(e, vi, i);
                    continue;
                }
                if (best < 0 || l.aheadAt[best] >= at) break;
                int hit = l.aheadHit[best], loop = l.aheadLoop[best];
                double when = l.aheadAt[best];
                for (int k = best; k + 1 < l.nAhead; k++) {
                    l.aheadHit[k] = l.aheadHit[k + 1];
                    l.aheadLoop[k] = l.aheadLoop[k + 1];
                    l.aheadAt[k] = l.aheadAt[k + 1];
                }
                l.nAhead--;
                lookAhead(p, i);
                if (!ticks && p.rate > 0.0) runPending(e, (when - p.pos) / p.rate - FX_EPS, p, i);
                fire(e, vi, p, hit, loop, when);
            }
        }
    }

    /** The strummed notes, the echoes and their ends due by tick `at`; or, given a
     *  lane's key, the strummed notes of one line of it. */
    private void runPending(Engine e, double at, Play p, int line) {
        for (int guard = 0; guard < 2 * FX_PENDING; guard++) {
            int best = -1;
            for (int i = 0; i < nPend; i++) {
                Pend c = pend[i];
                if (c.at >= at || (best >= 0 && c.at >= pend[best].at)) continue;
                if (p == null || (c.kind == P_STRUM && c.line == line && c.vi == p.vi)) best = i;
            }
            if (best < 0) return;
            Pend x = pend[best];
            System.arraycopy(pend, best + 1, pend, best, nPend - best - 1);
            pend[--nPend] = null;
            if (x.kind == P_STRUM) {
                if (!play[x.vi].on || play[x.vi].line[x.line].serial != x.serial) continue;
                strike(e, x.vi, e.voices[x.vi].laneInst, x.note, x.frac, x.pan, x.line, x.serial, false);
            } else if (x.kind == P_ECHO) {
                int own = nextSerial();
                if (x.note < 0x20 || x.note > 0xffff) continue;
                strike(e, x.vi, x.inst, x.note, x.frac, x.pan, 0, own, true);
                pend(P_END, x.vi, 0, 0, own, x.at + x.dur, 0, 0, 0, 0);
            } else {
                int n = e.bgCount;
                for (int i = 0; i < n; i++) {
                    Voice b = e.bg[i];
                    if (b.fxSerial == x.serial && !b.fmOperator && b.active) endVoice(e, b);
                }
            }
        }
    }

    /** The next thing to happen, as a part of the tick now running. */
    private double nextDue() {
        double due = 2.0;
        for (int vi = 0; vi < MAX_VOICES; vi++) {
            Play p = play[vi];
            if (!p.on || p.rate <= 0.0 || (def[p.def].flags & F_TICKS) != 0) continue;
            for (int i = 0; i < p.nLines; i++) {
                Line l = p.line[i];
                for (int k = 0; k < l.nAhead; k++) due = dmin(due, (l.aheadAt[k] - p.pos) / p.rate);
                if (l.serial != 0) due = dmin(due, (l.endAt - p.pos) / p.rate);
            }
        }
        for (int i = 0; i < nPend; i++) due = dmin(due, pend[i].at);
        return due < 1.0 ? due : 2.0;
    }

    /** Everything up to `part` (0…1) of the tick now running. */
    private void run(Engine e, double part) {
        e.releaseCapHold = true;
        for (int vi = 0; vi < MAX_VOICES; vi++) {
            Play p = play[vi];
            if (!p.on) continue;
            if ((def[p.def].flags & F_TICKS) != 0) {
                /* On the ticks alone: at the one each is nearest. */
                if (part == 0.0) runPlay(e, vi, p, p.pos + 0.5 * p.rate - FX_EPS);
            } else {
                runPlay(e, vi, p, p.pos + part * p.rate + FX_EPS);
            }
        }
        runPending(e, part + FX_EPS, null, 0);
        e.releaseCapHold = false;
        Trigger.capBackgroundVoices(e);
        due = nextDue();
    }

    /** At every frame (Mixer). */
    void frame(Engine e, double spt) {
        if (e.samplesIntoTick >= due * spt) run(e, dmin(1.0, e.samplesIntoTick / spt));
    }

    /** A key is over: its voice has gone, was let go, faded or cut. The children
     *  are seen out by it (Tick.followParent), then it goes. */
    private void seeOut(Engine e, int vi, Play p) {
        Voice c = e.voices[vi];
        if (p.on) {
            if (c.keyOff) letGo(e, vi, -1);
            p.on = false;
            p.drain = true;
        }
        if (c.noteWasCut) Trigger.cutLayerChildren(e, vi);
        if (c.rampOutSamples <= 0 && !c.noteWasCut) {
            for (int i = 0; i < e.bgCount; i++) if (e.bg[i].active && ofLine(e.bg[i], vi, -1)) return;
        }
        c.active = c.ranOut = false;
        c.fxKey = false;
        p.drain = false;
    }

    /** At the start of every tick, after its row's events and before its effects. */
    void tick(Engine e) {
        for (int i = 0; i < nPend; i++) pend[i].at -= 1.0;
        for (int vi = 0; vi < MAX_VOICES; vi++) {
            Play p = play[vi];
            Voice c = e.voices[vi];
            if (p.nAct > 0 || p.on) {
                for (int i = 0; i < p.nAct; i++) p.act[i].age += 1.0;
                if (!p.fresh) p.pos += p.rate;
                p.fresh = false;
                if (!c.active && !c.ranOut) p.stop();
                moveNote(p);
            }
            if (c.fxKey && (p.drain || !c.active || c.keyOff || c.noteFading || c.rampOutSamples > 0 || c.noteWasCut)) {
                seeOut(e, vi, p);
            }
            if (p.on) p.rate = 1.0 / cycleTicks(e, p);
        }
        run(e, 0.0);
    }

    /* ── the lane ── */

    /** A row's effector commands, read before its note (Row). */
    void cell(Engine e, int vi, Cell row, boolean again) {
        Play p = play[vi];
        for (int i = 0; i < 2; i++) {
            int op = i == 0 ? row.effect : e.tsWideCells ? row.effect2 : 0, k = op - OP_FX_A;
            p.rowDef[i] = !again && k >= 0 && k < FX_DEFS && def[k] != null ? k : -1;
            p.rowArg[i] = i == 0 ? row.effectArg : row.effectArg2;
        }
    }

    /** Does effector k play notes of its own? */
    private boolean plays(int k) { return k >= 0 && (def[k].flags & (F_CHORD | F_STEPS)) != 0; }

    private void command(Play p, int k, int arg) {
        int i = 0;
        while (i < p.nAct && p.act[i].def != k) i++;
        if (i == FX_ACTS) return;
        if (i == p.nAct) p.nAct++;
        p.act[i].def = k;
        p.act[i].age = -1.0;        /* the tick now starting makes it 0 (tick) */
        digits(def[k], arg, p.act[i].v);
    }

    /** A new note on lane vi, whoever plays it: the last one's effectors are over,
     *  its notes taking the New Note Action of their instrument. */
    void restruck(Engine e, int vi) {
        Voice c = e.voices[vi];
        if (c.fxKey) {
            Trigger.fxDisplace(e, vi, -1);
            c.fxKey = false;
            c.active = c.ranOut = false;
        }
        play[vi].stop();
    }

    /** Lane vi's voice becomes the key of a note effector k plays. */
    private void keyDown(Engine e, int vi, int k, double note, int inst, int vol) {
        Play p = play[vi];
        p.def = k;
        p.bare = inst == 0;
        Trigger.triggerFxKey(e, vi, note, inst, vol, p.seed);
        p.note = note;
        p.on = true;
        p.drain = false;
        p.fresh = true;
        p.rate = 0.0;
    }

    /** The note of this row, if an effector of the row plays notes: true when it
     *  has been taken as a key. */
    boolean strike(Engine e, int vi, double note, int inst, int vol) {
        Play p = play[vi];
        int k = -1;
        for (int i = 0; i < 2; i++) if (plays(p.rowDef[i])) k = p.rowDef[i];
        if (k < 0) return false;
        restruck(e, vi);
        keyDown(e, vi, k, note, inst, vol);
        return true;
    }

    /** The row's commands take hold, its note struck or not. One that plays notes,
     *  given to a note that sounds without it, takes that note over as its key. */
    void commands(Engine e, int vi) {
        Play p = play[vi];
        Voice c = e.voices[vi];
        if (p.rowDef[0] < 0 && p.rowDef[1] < 0) return;
        if (!c.active) { p.rowDef[0] = p.rowDef[1] = -1; return; }
        for (int i = 0; i < 2; i++) {
            int k = p.rowDef[i], vol = c.noteVolume;
            double note = c.fxKey ? p.note : c.noteVal;
            if (!plays(k) || (p.on && p.def == k) || c.keyOff || c.noteFading) continue;
            if (!c.fxKey) Trigger.maybeSpawnBackgroundForNna(e, c, vi, 0);
            restruck(e, vi);
            keyDown(e, vi, k, note, 0, vol);
        }
        for (int i = 0; i < 2; i++) {
            if (p.rowDef[i] >= 0) command(p, p.rowDef[i], p.rowArg[i]);
            p.rowDef[i] = -1;
        }
        if (p.on) {
            if (p.fresh) p.key = p.keys++;
            build(e, p, p.fresh);
        }
        moveNote(p);
    }

    /** The lanes fall silent by something that is not music: nothing more of
     *  theirs is struck, an echo included. */
    void silence() {
        for (Play p : play) p.stop();
        java.util.Arrays.fill(pend, 0, nPend, null);
        nPend = 0;
    }
}
