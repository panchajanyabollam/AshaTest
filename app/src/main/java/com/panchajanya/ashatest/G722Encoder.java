package com.panchajanya.ashatest;

/**
 * G.722 encoder, 64 kbit/s, 16 kHz input. Port of the public-domain
 * ITU-T G.722 reference algorithm as implemented in spandsp/libg722
 * (the same code Android's own ASHA implementation uses).
 *
 * 320 input samples (20 ms) -> 160 output bytes.
 */
public final class G722Encoder {

    private static final int[] Q6 = {0, 35, 72, 110, 150, 190, 233, 276, 323, 370, 422, 473, 530, 587, 650, 714,
            786, 858, 940, 1023, 1121, 1219, 1339, 1458, 1612, 1765, 1980, 2195, 2557, 2919, 0, 0};
    private static final int[] ILN = {0, 63, 62, 31, 30, 29, 28, 27, 26, 25, 24, 23, 22, 21, 20, 19, 18, 17, 16,
            15, 14, 13, 12, 11, 10, 9, 8, 7, 6, 5, 4, 0};
    private static final int[] ILP = {0, 61, 60, 59, 58, 57, 56, 55, 54, 53, 52, 51, 50, 49, 48, 47, 46, 45, 44,
            43, 42, 41, 40, 39, 38, 37, 36, 35, 34, 33, 32, 0};
    private static final int[] WL = {-60, -30, 58, 172, 334, 538, 1198, 3042};
    private static final int[] RL42 = {0, 7, 6, 5, 4, 3, 2, 1, 7, 6, 5, 4, 3, 2, 1, 0};
    private static final int[] ILB = {2048, 2093, 2139, 2186, 2233, 2282, 2332, 2383, 2435, 2489, 2543, 2599, 2656,
            2714, 2774, 2834, 2896, 2960, 3025, 3091, 3158, 3228, 3298, 3371, 3444, 3520, 3597, 3676, 3756, 3838,
            3922, 4008};
    private static final int[] QM4 = {0, -20456, -12896, -8968, -6288, -4240, -2584, -1200, 20456, 12896, 8968,
            6288, 4240, 2584, 1200, 0};
    private static final int[] QM2 = {-7408, -1616, 7408, 1616};
    private static final int[] QMF = {3, -11, 12, 32, -210, 951, 3876, -805, 362, -156, 53, -11};
    private static final int[] IHN = {0, 1, 0};
    private static final int[] IHP = {0, 3, 2};
    private static final int[] WH = {0, -214, 798};
    private static final int[] RH2 = {2, 1, 2, 1};

    private static final class Band {
        int s, sp, sz, nb, det;
        final int[] r = new int[3];
        final int[] a = new int[3];
        final int[] ap = new int[3];
        final int[] p = new int[3];
        final int[] d = new int[7];
        final int[] b = new int[7];
        final int[] bp = new int[7];
        final int[] sg = new int[7];
    }

    private final Band[] band = {new Band(), new Band()};
    private final int[] x = new int[24];

    public G722Encoder() {
        band[0].det = 32;
        band[1].det = 8;
    }

    private static int sat(int v) {
        if (v > 32767) return 32767;
        if (v < -32768) return -32768;
        return v;
    }

    private void block4(int bi, int d) {
        Band s = band[bi];
        int wd1, wd2, wd3;
        // RECONS
        s.d[0] = d;
        s.r[0] = sat(s.s + d);
        // PARREC
        s.p[0] = sat(s.sz + d);
        // UPPOL2
        for (int i = 0; i < 3; i++) s.sg[i] = s.p[i] >> 15;
        wd1 = sat(s.a[1] << 2);
        wd2 = (s.sg[0] == s.sg[1]) ? -wd1 : wd1;
        if (wd2 > 32767) wd2 = 32767;
        wd3 = (wd2 >> 7) + ((s.sg[0] == s.sg[2]) ? 128 : -128);
        wd3 += (s.a[2] * 32512) >> 15;
        if (wd3 > 12288) wd3 = 12288;
        else if (wd3 < -12288) wd3 = -12288;
        s.ap[2] = wd3;
        // UPPOL1
        s.sg[0] = s.p[0] >> 15;
        s.sg[1] = s.p[1] >> 15;
        wd1 = (s.sg[0] == s.sg[1]) ? 192 : -192;
        wd2 = (s.a[1] * 32640) >> 15;
        s.ap[1] = sat(wd1 + wd2);
        wd3 = sat(15360 - s.ap[2]);
        if (s.ap[1] > wd3) s.ap[1] = wd3;
        else if (s.ap[1] < -wd3) s.ap[1] = -wd3;
        // UPZERO
        wd1 = (d == 0) ? 0 : 128;
        s.sg[0] = d >> 15;
        for (int i = 1; i < 7; i++) {
            s.sg[i] = s.d[i] >> 15;
            wd2 = (s.sg[i] == s.sg[0]) ? wd1 : -wd1;
            wd3 = (s.b[i] * 32640) >> 15;
            s.bp[i] = sat(wd2 + wd3);
        }
        // DELAYA
        for (int i = 6; i > 0; i--) {
            s.d[i] = s.d[i - 1];
            s.b[i] = s.bp[i];
        }
        for (int i = 2; i > 0; i--) {
            s.r[i] = s.r[i - 1];
            s.p[i] = s.p[i - 1];
            s.a[i] = s.ap[i];
        }
        // FILTEP
        wd1 = sat(s.r[1] + s.r[1]);
        wd1 = (s.a[1] * wd1) >> 15;
        wd2 = sat(s.r[2] + s.r[2]);
        wd2 = (s.a[2] * wd2) >> 15;
        s.sp = sat(wd1 + wd2);
        // FILTEZ
        s.sz = 0;
        for (int i = 6; i > 0; i--) {
            wd1 = sat(s.d[i] + s.d[i]);
            s.sz += (s.b[i] * wd1) >> 15;
        }
        s.sz = sat(s.sz);
        // PREDIC
        s.s = sat(s.sp + s.sz);
    }

    /** Encodes an even number of 16-bit samples; writes samples/2 bytes into out at outOff. */
    public int encode(short[] pcm, int len, byte[] out, int outOff) {
        int n = 0;
        for (int j = 0; j + 1 < len; j += 2) {
            System.arraycopy(x, 2, x, 0, 22);
            x[22] = pcm[j];
            x[23] = pcm[j + 1];
            int sumodd = 0, sumeven = 0;
            for (int i = 0; i < 12; i++) {
                sumodd += x[2 * i] * QMF[i];
                sumeven += x[2 * i + 1] * QMF[11 - i];
            }
            int xlow = (sumeven + sumodd) >> 14;
            int xhigh = (sumeven - sumodd) >> 14;

            // Low band
            Band lo = band[0];
            int el = sat(xlow - lo.s);
            int wd = (el >= 0) ? el : -(el + 1);
            int i;
            for (i = 1; i < 30; i++) {
                int wd1 = (Q6[i] * lo.det) >> 12;
                if (wd < wd1) break;
            }
            int ilow = (el < 0) ? ILN[i] : ILP[i];
            int ril = ilow >> 2;
            int dlow = (lo.det * QM4[ril]) >> 15;
            int il4 = RL42[ril];
            wd = (lo.nb * 127) >> 7;
            lo.nb = wd + WL[il4];
            if (lo.nb < 0) lo.nb = 0;
            else if (lo.nb > 18432) lo.nb = 18432;
            int wd1 = (lo.nb >> 6) & 31;
            int wd2 = 8 - (lo.nb >> 11);
            int wd3 = (wd2 < 0) ? (ILB[wd1] << -wd2) : (ILB[wd1] >> wd2);
            lo.det = wd3 << 2;
            block4(0, dlow);

            // High band
            Band hi = band[1];
            int eh = sat(xhigh - hi.s);
            wd = (eh >= 0) ? eh : -(eh + 1);
            wd1 = (564 * hi.det) >> 12;
            int mih = (wd >= wd1) ? 2 : 1;
            int ihigh = (eh < 0) ? IHN[mih] : IHP[mih];
            int dhigh = (hi.det * QM2[ihigh]) >> 15;
            int ih2 = RH2[ihigh];
            wd = (hi.nb * 127) >> 7;
            hi.nb = wd + WH[ih2];
            if (hi.nb < 0) hi.nb = 0;
            else if (hi.nb > 22528) hi.nb = 22528;
            wd1 = (hi.nb >> 6) & 31;
            wd2 = 10 - (hi.nb >> 11);
            wd3 = (wd2 < 0) ? (ILB[wd1] << -wd2) : (ILB[wd1] >> wd2);
            hi.det = wd3 << 2;
            block4(1, dhigh);

            out[outOff + n++] = (byte) ((ihigh << 6) | ilow);
        }
        return n;
    }
}
