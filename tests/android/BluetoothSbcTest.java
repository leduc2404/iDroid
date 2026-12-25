// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.Arrays;

/**
 * Unit tests for {@link BluetoothSbc}: header/CRC/pool/bounds validation, decoder history
 * preservation across rejected frames, all four sample-rate/channel modes, non-zero input and
 * output offsets, joint-stereo mask handling, bounded zero-scale output, and 16-bit PCM clamping.
 */
public final class BluetoothSbcTest {
    private static void check(boolean condition, String what) {
        if (!condition) throw new AssertionError(what);
    }

    private static int crc8(int value, int octet) {
        value ^= octet;
        for (int i = 0; i < 8; ++i) value = (value << 1) ^ ((value & 128) != 0 ? 0x1d : 0);
        return value & 255;
    }

    private static int formatByte(int rate, boolean joint) {
        return (rate == 44100 ? 0xb9 : 0xf9) | (joint ? 4 : 0);
    }

    private static void updateCrc(byte[] frame, int pos, int headerLen) {
        int sum = crc8(crc8(0x0f, frame[pos + 1] & 255), frame[pos + 2] & 255);
        for (int i = pos + 4; i < pos + headerLen; ++i) sum = crc8(sum, frame[i] & 255);
        frame[pos + 3] = (byte) sum;
    }

    private static byte[] buildFrame(int rate, boolean joint, int pool, int joinMask,
                                     byte[] scaleFactors, int payloadSeed) {
        int header = joint ? 13 : 12;
        byte[] frame = new byte[header + 2 * pool];
        frame[0] = (byte) 0x9c;
        frame[1] = (byte) formatByte(rate, joint);
        frame[2] = (byte) pool;
        if (joint) frame[4] = (byte) joinMask;
        int sfOff = header - 8;
        System.arraycopy(scaleFactors, 0, frame, sfOff, 8);
        for (int i = 0; i < 2 * pool; ++i) {
            frame[header + i] = (byte) (i * payloadSeed + 3);
        }
        updateCrc(frame, 0, header);
        return frame;
    }

    private static byte[] defaultScales() {
        return new byte[] {
                (byte) 0x82, (byte) 0x87, (byte) 0x54, (byte) 0x31,
                (byte) 0x21, (byte) 0x98, (byte) 0x32, (byte) 0x10
        };
    }

    private static void testRejectionsAndHistoryPreservation(int rate, boolean joint) {
        int minPool = 16;
        int maxPool = 40;
        int header = joint ? 13 : 12;
        BluetoothSbc dec = new BluetoothSbc(rate, joint, minPool, maxPool);
        BluetoothSbc clean = new BluetoothSbc(rate, joint, minPool, maxPool);

        byte[] warm = buildFrame(rate, joint, 32, 0x20, defaultScales(), 17);
        short[] pcmA = new short[256];
        short[] pcmB = new short[256];
        check(dec.decode(warm, 0, pcmA, 0) == warm.length, "warm decode should succeed");
        check(clean.decode(warm, 0, pcmB, 0) == warm.length, "clean warm decode should succeed");
        check(Arrays.equals(pcmA, pcmB), "identical decoders must match on warm frame");

        // Keep sentinel samples in pcmA to verify rejected calls do not write PCM output.
        Arrays.fill(pcmA, (short) 12345);
        short[] sentinel = pcmA.clone();

        // Empty input and truncated headers that still start with a valid syncword/format/pool.
        byte[] shortHeader = Arrays.copyOf(warm, header - 1);
        byte[] tailHeader = new byte[header];
        System.arraycopy(shortHeader, 0, tailHeader, 1, header - 1);
        check(dec.decode(new byte[0], 0, pcmA, 0) == -1, "empty input");
        check(dec.decode(shortHeader, 0, pcmA, 0) == -1, "valid header truncated before end");
        check(dec.decode(tailHeader, 1, pcmA, 0) == -1, "valid header prefix past buffer room");

        // Negative, end-of-buffer, and overflowing source offsets.
        check(dec.decode(warm, -1, pcmA, 0) == -1, "negative pos");
        check(dec.decode(warm, warm.length, pcmA, 0) == -1, "pos equal to buffer length");
        check(dec.decode(warm, Integer.MAX_VALUE, pcmA, 0) == -1, "overflowing pos");

        // Negative or insufficient output buffer offset.
        check(dec.decode(warm, 0, pcmA, -1) == -1, "negative at");
        check(dec.decode(warm, 0, pcmA, 1) == -1, "at leaves fewer than 256 samples");
        check(dec.decode(warm, 0, new short[255], 0) == -1, "pcm shorter than 256 samples");

        // Wrong syncword.
        byte[] badSync = warm.clone();
        badSync[0] = (byte) 0x9d;
        check(dec.decode(badSync, 0, pcmA, 0) == -1, "wrong syncword");

        // Wrong sample-rate or joint-stereo format byte.
        byte[] badFormat = warm.clone();
        badFormat[1] ^= (byte) 0x40;
        updateCrc(badFormat, 0, header);
        check(dec.decode(badFormat, 0, pcmA, 0) == -1, "mismatched sample rate");

        byte[] badJoint = warm.clone();
        badJoint[1] ^= (byte) 0x04;
        updateCrc(badJoint, 0, header);
        check(dec.decode(badJoint, 0, pcmA, 0) == -1, "mismatched channel mode");

        // Bad header CRC.
        byte[] badCrc = warm.clone();
        badCrc[3] ^= 1;
        check(dec.decode(badCrc, 0, pcmA, 0) == -1, "bad CRC");

        // Bitpool below minPool and above maxPool.
        byte[] tooLow = buildFrame(rate, joint, minPool - 1, 0x20, defaultScales(), 13);
        byte[] tooHigh = buildFrame(rate, joint, maxPool + 1, 0x20, defaultScales(), 13);
        check(dec.decode(tooLow, 0, pcmA, 0) == -1, "pool below minPool");
        check(dec.decode(tooHigh, 0, pcmA, 0) == -1, "pool above maxPool");

        // Truncated payload (valid header and CRC, missing last byte).
        check(dec.decode(Arrays.copyOf(warm, warm.length - 1), 0, pcmA, 0) == -1,
                "truncated payload");

        check(Arrays.equals(pcmA, sentinel), "rejected frames must not touch output PCM");

        // Decode a second valid frame: filter history must match the clean decoder bit-for-bit.
        byte[] next = buildFrame(rate, joint, 24, 0x4a, defaultScales(), 29);
        check(dec.decode(next, 0, pcmA, 0) == next.length, "post-reject decode should succeed");
        check(clean.decode(next, 0, pcmB, 0) == next.length, "clean post-reject decode should succeed");
        check(Arrays.equals(pcmA, pcmB), "rejected frames must not mutate filter history");
    }

    private static void testOffsetsAndPoolBoundaries(int rate, boolean joint) {
        int minPool = 10;
        int maxPool = 53;
        BluetoothSbc dec = new BluetoothSbc(rate, joint, minPool, maxPool);
        BluetoothSbc ref = new BluetoothSbc(rate, joint, minPool, maxPool);

        for (int pool : new int[] {minPool, maxPool}) {
            byte[] frame = buildFrame(rate, joint, pool, 0x56, defaultScales(), 19);
            byte[] paddedIn = new byte[7 + frame.length + 5];
            Arrays.fill(paddedIn, (byte) 0xaa);
            System.arraycopy(frame, 0, paddedIn, 7, frame.length);

            short[] paddedOut = new short[13 + 256 + 11];
            Arrays.fill(paddedOut, (short) -22222);
            short[] refOut = new short[256];

            int end = dec.decode(paddedIn, 7, paddedOut, 13);
            int refEnd = ref.decode(frame, 0, refOut, 0);
            check(end == 7 + frame.length, "non-zero pos should return exact end offset");
            check(refEnd == frame.length, "reference decode end offset");

            for (int i = 0; i < 13; ++i) {
                check(paddedOut[i] == -22222, "leading output guard modified");
            }
            for (int i = 0; i < 256; ++i) {
                check(paddedOut[13 + i] == refOut[i], "offset decode sample mismatch");
            }
            for (int i = 13 + 256; i < paddedOut.length; ++i) {
                check(paddedOut[i] == -22222, "trailing output guard modified");
            }
        }
    }

    private static void testJointStereoMaskIgnoresSubband7Bit() {
        // Assign scale factor 10 exclusively to subband 7 in both channels so allocate(16) puts
        // 8 bits in each channel's subband 7 and 0 bits elsewhere. With non-zero, distinct channel
        // payloads, applying reserved mask bit 0 (0x01) would change the decoded PCM noticeably.
        byte[] subband7Only = new byte[] {
                0, 0, 0, 0x0a,
                0, 0, 0, 0x0a
        };
        BluetoothSbc a = new BluetoothSbc(44100, true, 16, 40);
        BluetoothSbc b = new BluetoothSbc(44100, true, 16, 40);
        byte[] f0 = buildFrame(44100, true, 16, 0xfe, subband7Only, 23);
        byte[] f1 = buildFrame(44100, true, 16, 0xff, subband7Only, 23);
        short[] out0 = new short[256];
        short[] out1 = new short[256];
        check(a.decode(f0, 0, out0, 0) == f0.length, "joint mask 0xfe decode");
        check(b.decode(f1, 0, out1, 0) == f1.length, "joint mask 0xff decode");
        boolean nonZero = false;
        boolean channelsDiffer = false;
        for (int i = 0; i < out0.length; i += 2) {
            if (out0[i] != 0 || out0[i + 1] != 0) nonZero = true;
            if (out0[i] != out0[i + 1]) channelsDiffer = true;
        }
        check(nonZero, "subband 7 fixture must produce non-zero PCM");
        check(channelsDiffer, "subband 7 fixture must exercise distinct L/R samples");
        check(Arrays.equals(out0, out1), "joint stereo LSB (subband 7) must be ignored");
    }

    private static void testZeroScalesProduceLowAmplitudeOutput() {
        byte[] zeros = new byte[8];
        byte[] frame = buildFrame(48000, false, 16, 0, zeros, 0);
        // Zero payload bytes too.
        Arrays.fill(frame, 12, frame.length, (byte) 0);
        updateCrc(frame, 0, 12);

        BluetoothSbc dec = new BluetoothSbc(48000, false, 16, 32);
        short[] pcm = new short[256];
        int peak = 0;
        // SBC midpoint reconstruction adds +1/levels to raw 0 with scale 2^1, yielding a small
        // non-zero DC floor measured at [-5, 2] across 4 consecutive frames.
        for (int i = 0; i < 4; ++i) {
            check(dec.decode(frame, 0, pcm, 0) == frame.length, "zero-scale decode");
            for (short s : pcm) {
                int mag = Math.abs((int) s);
                if (mag > peak) peak = mag;
            }
        }
        check(peak <= 8, "zero-scale frame exceeded low-amplitude bound: " + peak);
    }

    private static void testSaturationClamping() {
        // Max scale factors (15) across all 16 channel-subbands push synthesis output far past
        // [-32768, 32767] and must saturate cleanly instead of wrapping.
        byte[] maxScales = new byte[8];
        Arrays.fill(maxScales, (byte) 0xff);
        byte[] frame = buildFrame(48000, false, 53, 0, maxScales, 0);
        Arrays.fill(frame, 12, frame.length, (byte) 0xff);
        updateCrc(frame, 0, 12);

        BluetoothSbc dec = new BluetoothSbc(48000, false, 16, 53);
        short[] pcm = new short[256];
        boolean hitMax = false;
        boolean hitMin = false;
        for (int i = 0; i < 4; ++i) {
            check(dec.decode(frame, 0, pcm, 0) == frame.length, "max-scale decode");
            for (short s : pcm) {
                if (s == Short.MAX_VALUE) hitMax = true;
                if (s == Short.MIN_VALUE) hitMin = true;
            }
        }
        check(hitMax || hitMin, "max-scale full-code frame should exercise PCM saturation");
    }

    public static void main(String[] args) {
        for (int rate : new int[] {44100, 48000}) {
            for (boolean joint : new boolean[] {false, true}) {
                testRejectionsAndHistoryPreservation(rate, joint);
                testOffsetsAndPoolBoundaries(rate, joint);
            }
        }
        testJointStereoMaskIgnoresSubband7Bit();
        testZeroScalesProduceLowAmplitudeOutput();
        testSaturationClamping();
        System.out.println("BluetoothSbcTest: ok");
    }
}
