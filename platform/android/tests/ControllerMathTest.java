// SPDX-License-Identifier: MPL-2.0
package com.tyranor.next.qlie;

public final class ControllerMathTest {
    private static void eq(float actual, float expected, String label) {
        if (Math.abs(actual - expected) > 1e-5f) {
            throw new AssertionError(label + ": expected " + expected + ", got " + actual);
        }
    }

    public static void main(String[] args) {
        eq(ControllerMath.axis(0.5f, -1f, 1f, 0.1f, false, false), 0.5f, "positive axis");
        eq(ControllerMath.axis(0.05f, -1f, 1f, 0.1f, false, false), 0f, "deadzone");
        eq(ControllerMath.axis(0.5f, -1f, 1f, 0.1f, false, true), -0.5f, "inverted axis");
        eq(ControllerMath.axis(0.5f, 0f, 1f, 0.05f, true, false), 0.5f, "trigger");
        eq(ControllerMath.axis(Float.NaN, -1f, 1f, 0f, false, false), 0f, "nan");
        System.out.println("ControllerMathTest OK");
    }
}
