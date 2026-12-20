package com.mybrain.engine;

/** float <-> IEEE 754 half precision (float16), round to nearest even. */
public final class Half {
    private Half() {}

    public static short fromFloat(float f) {
        int x = Float.floatToRawIntBits(f);
        int sign = (x >>> 16) & 0x8000;
        int exp = (x >>> 23) & 0xFF;
        int mant = x & 0x7FFFFF;
        if (exp == 0xFF) return (short) (sign | 0x7C00 | (mant != 0 ? 0x200 : 0));   // inf / nan
        int e = exp - 127 + 15;
        if (e >= 0x1F) return (short) (sign | 0x7C00);                              // too big: inf
        if (e <= 0) {                                                               // subnormal or zero
            if (e < -10) return (short) sign;
            mant |= 0x800000;
            int shift = 14 - e;
            int half = mant >> shift;
            int rem = mant & ((1 << shift) - 1), mid = 1 << (shift - 1);
            if (rem > mid || (rem == mid && (half & 1) != 0)) half++;
            return (short) (sign | half);
        }
        int half = (e << 10) | (mant >> 13);
        int rem = mant & 0x1FFF;
        if (rem > 0x1000 || (rem == 0x1000 && (half & 1) != 0)) half++;            // may carry into exponent: fine
        return (short) (sign | half);
    }

    public static float toFloat(short h) {
        int v = h & 0xFFFF;
        int sign = (v & 0x8000) << 16;
        int exp = (v >>> 10) & 0x1F;
        int mant = v & 0x3FF;
        if (exp == 0) {
            if (mant == 0) return Float.intBitsToFloat(sign);
            float f = mant * 0x1.0p-24f;
            return sign != 0 ? -f : f;
        }
        if (exp == 0x1F) return Float.intBitsToFloat(sign | 0x7F800000 | (mant << 13));
        return Float.intBitsToFloat(sign | ((exp - 15 + 127) << 23) | (mant << 13));
    }
}
