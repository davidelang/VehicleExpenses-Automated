package com.davidlang.vehicleexpensesautomated.ui.util;

import com.baidu.paddle.lite.Tensor;

/** CTC argmax of a recognizer output. The softmax stays in the native tensor. */
public final class PaddleRecDecode {
    public static final class Text {
        public final String text;
        public final String perCharProbs;
        public final float confidence;
        public final String ocrProbs;
        public final String nanTrace;

        Text(String text, String perCharProbs, float confidence, String ocrProbs, String nanTrace) {
            this.text = text;
            this.perCharProbs = perCharProbs;
            this.confidence = confidence;
            this.ocrProbs = ocrProbs;
            this.nanTrace = nanTrace;
        }
    }

    private PaddleRecDecode() {}

    public static native void enableNanTrace();

    public static native void disableNanTrace();

    private static native String[] decode(Tensor tensor, String[] dictionary, int[] allowed, boolean numeric);

    public static Text decodeText(Tensor tensor, String[] dictionary, int[] allowed, boolean numeric) {
        String[] parts = decode(tensor, dictionary, allowed, numeric);
        if (parts == null || parts.length < 5) {
            throw new IllegalStateException("rec decode returned no text");
        }
        float confidence;
        try {
            confidence = Float.parseFloat(parts[2]);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("rec decode confidence " + parts[2]);
        }
        return new Text(parts[0], parts[1], confidence, parts[3], parts[4]);
    }
}
