package com.plcstudy.s7comm;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * S7 주소 하나 (예: DB1.DBW0, MW10, I0.0, Q0.1, M10.3, DB2.DBD4)
 * 독일식 표기(E=입력, A=출력)와 TIA Portal의 '%' 표기도 받아들인다.
 */
public final class S7Address {

    public static final int AREA_I = 0x81;   // 입력 (I / E)
    public static final int AREA_Q = 0x82;   // 출력 (Q / A)
    public static final int AREA_M = 0x83;   // 메모리 (M)
    public static final int AREA_DB = 0x84;  // 데이터 블록 (DB)

    /** 데이터 형식. size = 바이트 수 (BOOL은 비트 1개) */
    public enum Type {
        BOOL(1), BYTE(1), CHAR(1), WORD(2), INT(2), DWORD(4), DINT(4), REAL(4);

        public final int size;

        Type(int size) {
            this.size = size;
        }
    }

    public final int area;
    public final int db;
    public final int byteOffset;
    public final int bit;
    public final Type type;

    public S7Address(int area, int db, int byteOffset, int bit, Type type) {
        this.area = area;
        this.db = db;
        this.byteOffset = byteOffset;
        this.bit = bit;
        this.type = type;
    }

    private static final Pattern DB_PATTERN =
            Pattern.compile("^DB(\\d+)\\.DB([XBWD])(\\d+)(?:\\.(\\d+))?$");
    private static final Pattern AREA_PATTERN =
            Pattern.compile("^([IEQAM])([XBWD]?)(\\d+)(?:\\.(\\d+))?$");

    /**
     * 주소 문자열 해석.
     * @param forced null 이면 주소 크기에 따라 자동 (X→BOOL, B→BYTE, W→INT, D→DINT)
     * @throws IllegalArgumentException 형식이 잘못되었을 때 (메시지는 화면에 그대로 표시)
     */
    public static S7Address parse(String text, Type forced) {
        String t = text.trim().toUpperCase(Locale.ROOT).replace(" ", "").replace("%", "");
        if (t.isEmpty()) throw new IllegalArgumentException("주소를 입력하세요");

        int area;
        int db = 0;
        char size;
        String offStr;
        String bitStr;

        Matcher m = DB_PATTERN.matcher(t);
        if (m.matches()) {
            area = AREA_DB;
            db = parseInt(m.group(1), "DB 번호");
            if (db < 1 || db > 65535) throw new IllegalArgumentException("DB 번호는 1~65535 입니다");
            size = m.group(2).charAt(0);
            offStr = m.group(3);
            bitStr = m.group(4);
        } else {
            m = AREA_PATTERN.matcher(t);
            if (!m.matches()) {
                throw new IllegalArgumentException("주소 형식 오류: " + text.trim()
                        + "\n예) DB1.DBX0.0  DB1.DBW2  MW10  M0.0  I0.0  Q0.1  MD20");
            }
            char a = m.group(1).charAt(0);
            area = (a == 'I' || a == 'E') ? AREA_I : (a == 'Q' || a == 'A') ? AREA_Q : AREA_M;
            String s = m.group(2);
            bitStr = m.group(4);
            if (s.isEmpty()) {
                if (bitStr == null) {
                    throw new IllegalArgumentException("비트 주소는 '.비트'가 필요합니다 (예: M10.0), 워드는 MW10 처럼 입력");
                }
                size = 'X';
            } else {
                size = s.charAt(0);
            }
            offStr = m.group(3);
        }

        int off = parseInt(offStr, "바이트 주소");
        if (off < 0 || off > 0xFFFF) throw new IllegalArgumentException("바이트 주소는 0~65535 입니다");

        int bit = 0;
        if (size == 'X') {
            if (bitStr == null) throw new IllegalArgumentException("비트 번호가 필요합니다 (예: DB1.DBX0.3)");
            bit = parseInt(bitStr, "비트 번호");
            if (bit < 0 || bit > 7) throw new IllegalArgumentException("비트 번호는 0~7 입니다");
        } else if (bitStr != null) {
            throw new IllegalArgumentException("바이트/워드 주소에는 '.비트'를 붙이지 않습니다");
        }

        Type type = forced;
        switch (size) {
            case 'X':
                if (type == null) type = Type.BOOL;
                if (type != Type.BOOL) throw new IllegalArgumentException("비트 주소는 BOOL 형식만 됩니다");
                break;
            case 'B':
                if (type == null) type = Type.BYTE;
                if (type.size != 1 || type == Type.BOOL)
                    throw new IllegalArgumentException("바이트 주소(B)는 BYTE / CHAR 형식입니다");
                break;
            case 'W':
                if (type == null) type = Type.INT;
                if (type.size != 2) throw new IllegalArgumentException("워드 주소(W)는 WORD / INT 형식입니다");
                break;
            default: // 'D'
                if (type == null) type = Type.DINT;
                if (type.size != 4) throw new IllegalArgumentException("더블워드 주소(D)는 DWORD / DINT / REAL 형식입니다");
                break;
        }
        return new S7Address(area, db, off, bit, type);
    }

    private static int parseInt(String s, String what) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(what + " 숫자가 너무 큽니다");
        }
    }

    public boolean isBit() {
        return type == Type.BOOL;
    }

    /** 표준 표기 (영문 니모닉) */
    @Override
    public String toString() {
        String sz = isBit() ? "X" : type.size == 1 ? "B" : type.size == 2 ? "W" : "D";
        String tail = isBit() ? byteOffset + "." + bit : String.valueOf(byteOffset);
        if (area == AREA_DB) return "DB" + db + ".DB" + sz + tail;
        String a = area == AREA_I ? "I" : area == AREA_Q ? "Q" : "M";
        return isBit() ? a + tail : a + sz + tail;
    }

    public static String areaName(int area) {
        switch (area) {
            case AREA_I: return "I";
            case AREA_Q: return "Q";
            case AREA_M: return "M";
            case AREA_DB: return "DB";
        }
        return String.format("0x%02X", area);
    }

    // ------------------------------------------------------------------
    // 값 변환 (S7은 빅엔디언)
    // ------------------------------------------------------------------

    /** 표시 형식: 0=10진, 1=16진, 2=2진 */
    public String format(byte[] d, int radix) {
        if (isBit()) return (d[0] & 0x01) != 0 ? "TRUE" : "FALSE";
        long u = 0;
        for (int i = 0; i < type.size; i++) u = (u << 8) | (d[i] & 0xFF);
        if (radix == 1) {
            return "16#" + String.format("%0" + (type.size * 2) + "X", u);
        }
        if (radix == 2) {
            String b = Long.toBinaryString(u);
            StringBuilder sb = new StringBuilder("2#");
            int bits = type.size * 8;
            for (int i = b.length(); i < bits; i++) sb.append('0');
            sb.append(b);
            // 4비트마다 '_'로 구분
            StringBuilder out = new StringBuilder("2#");
            String digits = sb.substring(2);
            for (int i = 0; i < digits.length(); i++) {
                if (i > 0 && i % 4 == 0) out.append('_');
                out.append(digits.charAt(i));
            }
            return out.toString();
        }
        switch (type) {
            case BYTE: case WORD: case DWORD:
                return String.valueOf(u);
            case CHAR: {
                int c = (int) u;
                return (c >= 0x20 && c < 0x7F) ? "'" + (char) c + "'" : "16#" + String.format("%02X", c);
            }
            case INT:
                return String.valueOf((short) u);
            case DINT:
                return String.valueOf((int) u);
            case REAL: {
                float f = Float.intBitsToFloat((int) u);
                return trimFloat(f);
            }
            default:
                return String.valueOf(u);
        }
    }

    private static String trimFloat(float f) {
        if (Float.isNaN(f) || Float.isInfinite(f)) return String.valueOf(f);
        String s = String.valueOf(f);
        if (s.endsWith(".0")) s = s.substring(0, s.length() - 2);
        return s;
    }

    /**
     * 입력 문자열 → 바이트 배열.
     * 10진, 16#FF / 0xFF, 2#1010, TRUE/FALSE/1/0/ON/OFF, 'A'(CHAR), 실수(REAL) 지원
     */
    public byte[] encode(String text) {
        String t = text.trim().replace("_", "");
        if (t.isEmpty()) throw new IllegalArgumentException("값을 입력하세요");
        String up = t.toUpperCase(Locale.ROOT);

        if (isBit()) {
            switch (up) {
                case "1": case "TRUE": case "ON": return new byte[]{1};
                case "0": case "FALSE": case "OFF": return new byte[]{0};
            }
            throw new IllegalArgumentException("BOOL 값은 1/0, TRUE/FALSE, ON/OFF");
        }

        if (type == Type.REAL) {
            try {
                float f = Float.parseFloat(t.replace(",", "."));
                return toBytes(Float.floatToIntBits(f) & 0xFFFFFFFFL, 4);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("실수 값을 입력하세요 (예: 12.5, -0.3, 1e3)");
            }
        }

        if (type == Type.CHAR && t.length() == 3 && t.charAt(0) == '\'' && t.charAt(2) == '\'') {
            return new byte[]{(byte) t.charAt(1)};
        }

        long v;
        try {
            if (up.startsWith("16#")) v = Long.parseLong(up.substring(3), 16);
            else if (up.startsWith("0X")) v = Long.parseLong(up.substring(2), 16);
            else if (up.startsWith("2#")) v = Long.parseLong(up.substring(2), 2);
            else v = Long.parseLong(t);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("숫자 형식 오류 (10진, 16#FF, 2#1010)");
        }

        long min;
        long max;
        boolean literal = up.startsWith("16#") || up.startsWith("0X") || up.startsWith("2#");
        switch (type) {
            case INT:
                min = literal ? 0 : -32768; max = literal ? 0xFFFF : 32767; break;
            case DINT:
                min = literal ? 0 : Integer.MIN_VALUE; max = literal ? 0xFFFFFFFFL : Integer.MAX_VALUE; break;
            case BYTE: case CHAR:
                min = 0; max = 0xFF; break;
            case WORD:
                min = 0; max = 0xFFFF; break;
            default: // DWORD
                min = 0; max = 0xFFFFFFFFL; break;
        }
        if (v < min || v > max) {
            throw new IllegalArgumentException(type + " 범위는 " + min + " ~ " + max + " 입니다");
        }
        return toBytes(v, type.size);
    }

    private static byte[] toBytes(long v, int n) {
        byte[] b = new byte[n];
        for (int i = n - 1; i >= 0; i--) {
            b[i] = (byte) (v & 0xFF);
            v >>= 8;
        }
        return b;
    }
}
