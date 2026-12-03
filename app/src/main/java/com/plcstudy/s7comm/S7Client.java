package com.plcstudy.s7comm;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 지멘스 S7 통신 클라이언트 (S7-300 / S7-400 / S7-1200 / S7-1500 공통)
 *
 * 프로토콜 구성: TCP(102) → TPKT(RFC1006) → COTP(ISO 8073) → S7comm
 * 외부 라이브러리 없이 직접 구현. 한 번에 한 스레드에서만 호출할 것.
 */
public class S7Client {

    public interface Logger {
        void log(String msg);
    }

    /** 접속 유형 (원격 TSAP 상위 바이트) */
    public static final int CONN_PG = 1;
    public static final int CONN_OP = 2;
    public static final int CONN_BASIC = 3;

    private static final int MAX_VARS = 20; // 한 번에 읽고 쓰는 최대 항목 수

    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private int pduLength = 0;
    private int pduRef = 0;

    public Logger logger;
    /** true 면 송수신 프레임을 16진수로 로그에 남김 */
    public volatile boolean logFrames = true;

    public boolean isConnected() {
        return socket != null && socket.isConnected() && !socket.isClosed() && pduLength > 0;
    }

    /** CPU와 협상된 PDU 크기 (S7-300: 240, S7-400: 480, S7-1200: 240, S7-1500: 960 정도) */
    public int getPduLength() {
        return pduLength;
    }

    // ==================================================================
    // 연결
    // ==================================================================

    public void connect(String host, int port, int rack, int slot, int connType, int timeoutMs) throws IOException {
        close();
        Socket s = new Socket();
        try {
            s.setTcpNoDelay(true);
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            s.setSoTimeout(timeoutMs);
            socket = s;
            in = s.getInputStream();
            out = s.getOutputStream();

            // ---- 1) COTP 연결 요청 (CR) ----
            int remoteTsap = ((connType & 0xFF) << 8) | ((rack * 0x20 + slot) & 0xFF);
            byte[] cr = {
                    0x03, 0x00, 0x00, 0x16,                 // TPKT (길이 22)
                    0x11, (byte) 0xE0, 0x00, 0x00, 0x00, 0x01, 0x00, // COTP CR
                    (byte) 0xC0, 0x01, 0x0A,                // TPDU 크기 1024
                    (byte) 0xC1, 0x02, 0x01, 0x00,          // 내 TSAP 0x0100
                    (byte) 0xC2, 0x02, (byte) (remoteTsap >> 8), (byte) remoteTsap // 상대 TSAP
            };
            log(String.format("COTP 연결 요청 (랙 %d, 슬롯 %d, TSAP %04X)", rack, slot, remoteTsap));
            send(cr);
            byte[] cc = recvTpkt();
            if (cc.length < 2 || (cc[1] & 0xFF) != 0xD0) {
                throw new IOException("COTP 연결 거부 — 랙/슬롯 번호를 확인하세요");
            }

            // ---- 2) S7 통신 설정 (PDU 크기 협상) ----
            byte[] param = {
                    (byte) 0xF0, 0x00,
                    0x00, 0x01,       // 동시 작업 수 (호출)
                    0x00, 0x01,       // 동시 작업 수 (응답)
                    0x03, (byte) 0xC0 // 요청 PDU 960
            };
            pduLength = 960; // 협상 중 임시 값
            S7Response r = job(param, new byte[0]);
            if (r.param.length < 8) throw new IOException("통신 설정 응답이 올바르지 않습니다");
            pduLength = u16(r.param, 6);
            if (pduLength < 64) throw new IOException("PDU 크기가 너무 작습니다: " + pduLength);
            log("S7 연결 완료 — PDU 크기 " + pduLength + " 바이트");
        } catch (IOException e) {
            close();
            if (e instanceof SocketTimeoutException) throw new IOException("응답 시간 초과 — IP 주소와 네트워크를 확인하세요");
            throw e;
        }
    }

    public void close() {
        pduLength = 0;
        Socket s = socket;
        socket = null;
        in = null;
        out = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    // ==================================================================
    // 읽기
    // ==================================================================

    /** 변수 여러 개 읽기. PDU 크기에 맞춰 자동으로 나누어 요청. 항목별 오류는 결과에 담김 */
    public List<ReadResult> readVars(List<S7Address> vars) throws IOException {
        List<ReadResult> results = new ArrayList<>();
        int i = 0;
        while (i < vars.size()) {
            // 이번 요청에 넣을 개수 계산
            int reqSize = 10 + 2;  // S7 헤더 + (기능, 개수)
            int resSize = 12 + 2;
            int n = 0;
            while (i + n < vars.size() && n < MAX_VARS) {
                S7Address a = vars.get(i + n);
                int len = a.type.size;
                int itemRes = 4 + len + (len % 2);
                if (reqSize + 12 > pduLength || resSize + itemRes > pduLength) break;
                reqSize += 12;
                resSize += itemRes;
                n++;
            }
            if (n == 0) throw new IOException("PDU 크기가 너무 작습니다");
            results.addAll(readGroup(vars.subList(i, i + n)));
            i += n;
        }
        return results;
    }

    private List<ReadResult> readGroup(List<S7Address> vars) throws IOException {
        int n = vars.size();
        byte[] param = new byte[2 + 12 * n];
        param[0] = 0x04; // 변수 읽기
        param[1] = (byte) n;
        for (int k = 0; k < n; k++) {
            S7Address a = vars.get(k);
            if (a.isBit()) {
                putItem(param, 2 + 12 * k, 0x01, 1, a.db, a.area, a.byteOffset * 8 + a.bit);
            } else {
                putItem(param, 2 + 12 * k, 0x02, a.type.size, a.db, a.area, a.byteOffset * 8);
            }
        }
        S7Response r = job(param, new byte[0]);
        List<ReadResult> out = new ArrayList<>();
        int p = 0;
        for (int k = 0; k < n; k++) {
            S7Address a = vars.get(k);
            if (p + 4 > r.data.length) {
                out.add(new ReadResult(a, null, "응답 데이터 부족"));
                continue;
            }
            int ret = r.data[p] & 0xFF;
            int ts = r.data[p + 1] & 0xFF;
            int len = u16(r.data, p + 2);
            if (ret != 0xFF) {
                out.add(new ReadResult(a, null, S7Exception.describeItemError(ret)));
                p += 4;
                continue;
            }
            int bytes = (ts == 0x03 || ts == 0x04 || ts == 0x05) ? (len + 7) / 8 : len;
            if (p + 4 + bytes > r.data.length) throw new IOException("응답 길이 오류");
            byte[] d = new byte[bytes];
            System.arraycopy(r.data, p + 4, d, 0, bytes);
            out.add(new ReadResult(a, d, null));
            p += 4 + bytes;
            if (bytes % 2 == 1 && k < n - 1) p++; // 마지막 항목이 아니면 짝수로 맞춤
        }
        return out;
    }

    /** 연속된 바이트 영역 읽기 (크기 제한 없음, 자동으로 나눔) */
    public byte[] readArea(int area, int db, int start, int size) throws IOException {
        byte[] result = new byte[size];
        int maxChunk = pduLength - 18;
        int done = 0;
        while (done < size) {
            int len = Math.min(maxChunk, size - done);
            byte[] param = new byte[14];
            param[0] = 0x04;
            param[1] = 0x01;
            putItem(param, 2, 0x02, len, db, area, (start + done) * 8);
            S7Response r = job(param, new byte[0]);
            if (r.data.length < 4) throw new IOException("응답 데이터 부족");
            int ret = r.data[0] & 0xFF;
            if (ret != 0xFF) throw new S7Exception(S7Exception.describeItemError(ret));
            int ts = r.data[1] & 0xFF;
            int l = u16(r.data, 2);
            int bytes = (ts == 0x03 || ts == 0x04 || ts == 0x05) ? (l + 7) / 8 : l;
            if (bytes != len || r.data.length < 4 + bytes) throw new IOException("응답 길이 오류");
            System.arraycopy(r.data, 4, result, done, bytes);
            done += len;
        }
        return result;
    }

    // ==================================================================
    // 쓰기
    // ==================================================================

    /** 변수 하나 쓰기 (BOOL은 비트 단위로 씀) */
    public void writeVar(S7Address a, byte[] value) throws IOException {
        byte[] param = new byte[14];
        param[0] = 0x05; // 변수 쓰기
        param[1] = 0x01;
        byte[] data;
        if (a.isBit()) {
            putItem(param, 2, 0x01, 1, a.db, a.area, a.byteOffset * 8 + a.bit);
            data = new byte[]{0x00, 0x03, 0x00, 0x01, (byte) (value[0] != 0 ? 1 : 0)};
        } else {
            int len = a.type.size;
            putItem(param, 2, 0x02, len, a.db, a.area, a.byteOffset * 8);
            data = new byte[4 + len];
            data[1] = 0x04;
            putU16(data, 2, len * 8);
            System.arraycopy(value, 0, data, 4, len);
        }
        S7Response r = job(param, data);
        checkWriteResult(r, 1);
    }

    /** 연속된 바이트 영역 쓰기 (자동으로 나눔) */
    public void writeArea(int area, int db, int start, byte[] buf) throws IOException {
        int maxChunk = pduLength - 35;
        int done = 0;
        while (done < buf.length) {
            int len = Math.min(maxChunk, buf.length - done);
            byte[] param = new byte[14];
            param[0] = 0x05;
            param[1] = 0x01;
            putItem(param, 2, 0x02, len, db, area, (start + done) * 8);
            byte[] data = new byte[4 + len];
            data[1] = 0x04;
            putU16(data, 2, len * 8);
            System.arraycopy(buf, done, data, 4, len);
            S7Response r = job(param, data);
            checkWriteResult(r, 1);
            done += len;
        }
    }

    private void checkWriteResult(S7Response r, int count) throws IOException {
        if (r.data.length < count) throw new IOException("쓰기 응답 데이터 부족");
        for (int k = 0; k < count; k++) {
            int ret = r.data[k] & 0xFF;
            if (ret != 0xFF) throw new S7Exception("쓰기 실패: " + S7Exception.describeItemError(ret));
        }
    }

    // ==================================================================
    // CPU 정보 / 운전 상태
    // ==================================================================

    /** 시스템 상태 목록(SZL) 읽기 — 여러 조각으로 오면 이어 붙임. 반환: SZL 헤더(8바이트) 뒤의 레코드들 */
    public SzlResult readSzl(int id, int index) throws IOException {
        byte[] param = {0x00, 0x01, 0x12, 0x04, 0x11, 0x44, 0x01, 0x00};
        byte[] data = {(byte) 0xFF, 0x09, 0x00, 0x04,
                (byte) (id >> 8), (byte) id, (byte) (index >> 8), (byte) index};
        S7Response r = userData(param, data);

        java.io.ByteArrayOutputStream records = new java.io.ByteArrayOutputStream();
        int recLen = 0;
        boolean first = true;
        int guard = 0;
        while (true) {
            if (r.param.length < 12) throw new IOException("SZL 응답 형식 오류");
            int err = u16(r.param, 10);
            if (err != 0) throw new S7Exception(String.format("CPU 정보 읽기 거부 (SZL %04X, 오류 %04X) — 이 CPU에서 지원하지 않을 수 있음", id, err));
            if (r.data.length < 4 || (r.data[0] & 0xFF) != 0xFF) {
                throw new S7Exception(String.format("CPU 정보 읽기 거부 (SZL %04X)", id));
            }
            int dlen = u16(r.data, 2);
            int p = 4;
            if (first) {
                if (dlen < 8) throw new IOException("SZL 데이터 부족");
                recLen = u16(r.data, 8);
                p = 12;
                dlen -= 8;
                first = false;
            }
            records.write(r.data, p, Math.min(dlen, r.data.length - p));

            boolean last = (r.param[9] & 0xFF) == 0x00; // 마지막 데이터 단위
            if (last || ++guard > 50) break;
            int seq = r.param[7] & 0xFF;
            byte[] p2 = {0x00, 0x01, 0x12, 0x08, 0x12, 0x44, 0x01, (byte) seq, 0x00, 0x00, 0x00, 0x00};
            byte[] d2 = {0x0A, 0x00, 0x00, 0x00};
            r = userData(p2, d2);
        }
        return new SzlResult(recLen, records.toByteArray());
    }

    /** 운전 상태: "RUN", "STOP", 또는 알 수 없음 */
    public String readCpuState() throws IOException {
        SzlResult s = readSzl(0x0424, 0x0000);
        if (s.data.length < 4) return "알 수 없음";
        int st = s.data[3] & 0xFF;
        switch (st) {
            case 0x08: return "RUN";
            case 0x04: case 0x03: return "STOP";
            case 0x05: case 0x06: return "STARTUP";
            case 0x0F: return "HOLD";
        }
        return String.format("알 수 없음 (%02X)", st);
    }

    /** CPU 정보 (형식번호, 펌웨어, 모듈 이름 등) — 지원하지 않는 항목은 건너뜀 */
    public List<String> readCpuInfo() throws IOException {
        List<String> lines = new ArrayList<>();
        // 0x0011: 모듈 식별 (형식번호, 펌웨어)
        try {
            SzlResult s = readSzl(0x0011, 0x0000);
            for (int off = 0; s.recLen > 0 && off + s.recLen <= s.data.length; off += s.recLen) {
                int idx = u16(s.data, off);
                String code = ascii(s.data, off + 2, 20);
                if (idx == 0x0001 && !code.isEmpty()) lines.add("형식번호: " + code);
                if (idx == 0x0007 && s.recLen >= 28) {
                    lines.add(String.format("펌웨어: V%d.%d.%d",
                            s.data[off + 25] & 0xFF, s.data[off + 26] & 0xFF, s.data[off + 27] & 0xFF));
                }
            }
        } catch (S7Exception e) {
            lines.add("형식번호: (읽기 불가)");
        }
        // 0x001C: 구성요소 식별 (이름, 일련번호 등)
        try {
            SzlResult s = readSzl(0x001C, 0x0000);
            for (int off = 0; s.recLen > 0 && off + s.recLen <= s.data.length; off += s.recLen) {
                int idx = u16(s.data, off);
                String v = ascii(s.data, off + 2, Math.min(32, s.recLen - 2));
                if (v.isEmpty()) continue;
                switch (idx) {
                    case 0x0001: lines.add("PLC 이름: " + v); break;
                    case 0x0002: lines.add("모듈 이름: " + v); break;
                    case 0x0003: lines.add("설비 ID: " + v); break;
                    case 0x0005: lines.add("일련번호: " + v); break;
                    case 0x0007: lines.add("모듈 형식: " + v); break;
                }
            }
        } catch (S7Exception e) {
            lines.add("모듈 이름: (읽기 불가)");
        }
        return lines;
    }

    /** PLC STOP (S7-300/400 대부분 지원, S7-1200/1500은 거부할 수 있음) */
    public void plcStop() throws IOException {
        byte[] param = {0x29, 0, 0, 0, 0, 0, 0x09,
                'P', '_', 'P', 'R', 'O', 'G', 'R', 'A', 'M'};
        job(param, new byte[0]);
    }

    /** PLC RUN (웜 스타트) */
    public void plcRun() throws IOException {
        byte[] param = {0x28, 0, 0, 0, 0, 0, 0, (byte) 0xFD, 0x00, 0x00, 0x09,
                'P', '_', 'P', 'R', 'O', 'G', 'R', 'A', 'M'};
        job(param, new byte[0]);
    }

    // ==================================================================
    // 프레임 송수신
    // ==================================================================

    public static final class ReadResult {
        public final S7Address address;
        public final byte[] data;   // 실패 시 null
        public final String error;  // 성공 시 null

        ReadResult(S7Address address, byte[] data, String error) {
            this.address = address;
            this.data = data;
            this.error = error;
        }
    }

    public static final class SzlResult {
        public final int recLen;
        public final byte[] data;

        SzlResult(int recLen, byte[] data) {
            this.recLen = recLen;
            this.data = data;
        }
    }

    private static final class S7Response {
        byte[] param;
        byte[] data;
    }

    /** 작업 요청(ROSCTR 1) → 응답(ROSCTR 3) */
    private S7Response job(byte[] param, byte[] data) throws IOException {
        return transact(0x01, param, data);
    }

    /** 사용자 데이터(ROSCTR 7) → 응답(ROSCTR 7) */
    private S7Response userData(byte[] param, byte[] data) throws IOException {
        return transact(0x07, param, data);
    }

    private synchronized S7Response transact(int rosctr, byte[] param, byte[] data) throws IOException {
        if (socket == null) throw new IOException("연결되어 있지 않습니다");
        int ref = pduRef = (pduRef + 1) & 0xFFFF;
        int s7len = 10 + param.length + data.length;
        if (pduLength > 0 && s7len > pduLength) throw new IOException("요청이 PDU 크기를 넘습니다");

        byte[] f = new byte[4 + 3 + s7len];
        f[0] = 0x03;
        putU16(f, 2, f.length);                       // TPKT
        f[4] = 0x02; f[5] = (byte) 0xF0; f[6] = (byte) 0x80; // COTP DT, 마지막 단위
        f[7] = 0x32;                                  // S7 프로토콜 ID
        f[8] = (byte) rosctr;
        putU16(f, 11, ref);
        putU16(f, 13, param.length);
        putU16(f, 15, data.length);
        System.arraycopy(param, 0, f, 17, param.length);
        System.arraycopy(data, 0, f, 17 + param.length, data.length);

        try {
            send(f);
            byte[] s7;
            while (true) {
                s7 = recvS7();
                if (s7.length >= 6 && u16(s7, 4) == ref) break;
                log("다른 응답 번호 무시");
            }
            int ros = s7[1] & 0xFF;
            int hdr = (ros == 0x02 || ros == 0x03) ? 12 : 10;
            if (s7.length < hdr) throw new IOException("S7 응답이 너무 짧습니다");
            if (hdr == 12) {
                int ec = s7[10] & 0xFF;
                int ecode = s7[11] & 0xFF;
                if (ec != 0 || ecode != 0) {
                    throw new S7Exception(String.format("%s (오류 %02X%02X)",
                            S7Exception.describeHeaderError(ec, ecode), ec, ecode));
                }
            }
            int plen = u16(s7, 6);
            int dlen = u16(s7, 8);
            if (hdr + plen + dlen > s7.length) throw new IOException("S7 응답 길이 오류");
            S7Response r = new S7Response();
            r.param = new byte[plen];
            r.data = new byte[dlen];
            System.arraycopy(s7, hdr, r.param, 0, plen);
            System.arraycopy(s7, hdr + plen, r.data, 0, dlen);
            return r;
        } catch (S7Exception e) {
            throw e;
        } catch (SocketTimeoutException e) {
            close();
            throw new IOException("응답 시간 초과 — 연결을 끊었습니다");
        } catch (IOException e) {
            close();
            throw e;
        }
    }

    /** COTP DT 조각을 모아 S7 PDU 하나를 받음 */
    private byte[] recvS7() throws IOException {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        while (true) {
            byte[] cotp = recvTpkt();
            if (cotp.length < 3) throw new IOException("COTP 데이터 오류");
            int li = cotp[0] & 0xFF;
            int type = cotp[1] & 0xF0;
            if (type != 0xF0) {
                if (type == 0x80) throw new IOException("PLC가 연결을 끊었습니다 (COTP DR)");
                continue; // 그 밖의 COTP 패킷은 무시
            }
            boolean eot = (cotp[2] & 0x80) != 0;
            buf.write(cotp, li + 1, cotp.length - li - 1);
            if (eot) return buf.toByteArray();
        }
    }

    /** TPKT 하나 수신 → TPKT 헤더 뒤의 내용 반환 */
    private byte[] recvTpkt() throws IOException {
        byte[] h = readFully(4);
        if (h[0] != 0x03) throw new IOException("TPKT 헤더 오류");
        int len = u16(h, 2);
        if (len < 7 || len > 65535) throw new IOException("TPKT 길이 오류: " + len);
        byte[] body = readFully(len - 4);
        if (logFrames) log("RX " + hex(h) + " " + hex(body));
        return body;
    }

    private byte[] readFully(int n) throws IOException {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new EOFException("PLC가 연결을 끊었습니다");
            off += r;
        }
        return b;
    }

    private void send(byte[] f) throws IOException {
        if (logFrames) log("TX " + hex(f));
        out.write(f);
        out.flush();
    }

    private void log(String msg) {
        Logger l = logger;
        if (l != null) l.log(msg);
    }

    // ==================================================================
    // 공통 함수
    // ==================================================================

    /** 주소 항목 12바이트 (Any 포인터) */
    private static void putItem(byte[] p, int off, int transport, int amount, int db, int area, int bitAddr) {
        p[off] = 0x12;
        p[off + 1] = 0x0A;
        p[off + 2] = 0x10;
        p[off + 3] = (byte) transport;
        putU16(p, off + 4, amount);
        putU16(p, off + 6, area == S7Address.AREA_DB ? db : 0);
        p[off + 8] = (byte) area;
        p[off + 9] = (byte) (bitAddr >> 16);
        p[off + 10] = (byte) (bitAddr >> 8);
        p[off + 11] = (byte) bitAddr;
    }

    static int u16(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    static void putU16(byte[] b, int off, int v) {
        b[off] = (byte) (v >> 8);
        b[off + 1] = (byte) v;
    }

    private static String ascii(byte[] b, int off, int len) {
        int end = Math.min(off + len, b.length);
        StringBuilder sb = new StringBuilder();
        for (int i = off; i < end; i++) {
            int c = b[i] & 0xFF;
            if (c == 0) break;
            sb.append(c >= 0x20 && c < 0x7F ? (char) c : ' ');
        }
        return sb.toString().trim();
    }

    public static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 3);
        for (int i = 0; i < b.length; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format("%02X", b[i] & 0xFF));
        }
        return sb.toString();
    }
}
