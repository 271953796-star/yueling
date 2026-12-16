package home.moonbell;

/** G.711 mu-law, with 16 kHz microphone input reduced to 8 kHz mono. */
final class SpeechCodec {
    static final int RATE = 8000;
    static final int FRAME = Detector.FRAME / 2;

    private SpeechCodec() {}

    static byte[] encode(short[] input) {
        byte[] result = new byte[input.length / 2];
        for (int i = 0; i < result.length; i++) {
            int sample = (input[2 * i] + input[2 * i + 1]) / 2;
            int sign = sample < 0 ? 0x80 : 0;
            int biased = Math.min(Math.abs(sample), 32635) + 132;
            int exponent = Math.max(0, 24 - Integer.numberOfLeadingZeros(biased));
            int mantissa = (biased >> (exponent + 3)) & 15;
            result[i] = (byte) ~(sign | (exponent << 4) | mantissa);
        }
        return result;
    }

    static void decode(byte[] input, short[] output) {
        for (int i = 0; i < input.length; i++) {
            int code = ~input[i] & 255;
            int sample = (((code & 15) << 3) + 132) << ((code >>> 4) & 7);
            output[i] = (short) ((code & 128) == 0 ? sample - 132 : 132 - sample);
        }
    }
}
