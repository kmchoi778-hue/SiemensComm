package com.plcstudy.s7comm;

import java.io.IOException;

/** PLC가 오류로 응답했을 때 (통신 자체는 살아 있음) */
public class S7Exception extends IOException {

    public S7Exception(String message) {
        super(message);
    }

    /** S7 헤더의 오류 클래스/코드 설명 */
    public static String describeHeaderError(int errClass, int errCode) {
        int code = (errClass << 8) | errCode;
        switch (code) {
            case 0x8104: return "기능을 지원하지 않음 (CPU가 이 명령을 허용하지 않음)";
            case 0x8500: return "PDU 크기 초과";
            case 0xD209: return "블록이 없음";
            case 0xD401: return "PLC 상태가 맞지 않음 (이미 STOP/RUN 상태일 수 있음)";
            case 0xD405: return "운전 모드 변경 불가 (모드 스위치 또는 보호 설정 확인)";
            case 0x8304: case 0x8305: case 0x8306: case 0x8307:
                return "주소 또는 데이터 형식 오류";
            case 0x8404: return "통신 프로토콜 오류";
            case 0xD602: case 0xD603: case 0xD604: case 0xD605:
                return "보호 설정 때문에 거부됨 (암호/접근 레벨 확인)";
        }
        return "PLC 오류 응답";
    }

    /** 데이터 항목 리턴 코드 설명 */
    public static String describeItemError(int ret) {
        switch (ret) {
            case 0x01: return "하드웨어 오류";
            case 0x03: return "접근 거부 (PUT/GET 허용 · 최적화 블록 해제 확인)";
            case 0x05: return "주소 범위 초과 (DB 크기·주소 확인)";
            case 0x06: return "지원하지 않는 데이터 형식";
            case 0x07: return "데이터 형식 불일치";
            case 0x0A: return "대상이 없음 (DB 번호 확인)";
        }
        return "알 수 없는 오류";
    }
}
