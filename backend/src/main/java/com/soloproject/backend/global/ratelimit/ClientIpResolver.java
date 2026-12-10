package com.soloproject.backend.global.ratelimit;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 요청 제한의 IP 키 (PX X2, SPEC §10.3 키 정규화). {@link HttpServletRequest#getRemoteAddr()}만 쓰고 {@code X-Forwarded-For}·
 * {@code Forwarded} 등 클라이언트가 바꿀 수 있는 헤더는 읽지 않는다({@code server.forward-headers-strategy} 기본값 유지).
 * <p>
 * IP 리터럴일 때만 {@link InetAddress}로 정규화한다(IPv6 표기 통일, IPv4 대응 IPv6 → IPv4). 리터럴 형식을 먼저 확인하므로
 * {@link InetAddress#getByName}이 DNS를 조회하지 않는다. 리터럴이 아니면(정상적이면 없음) 원래 문자열 앞에 표시를 붙여 그대로 키로 쓴다.
 */
public final class ClientIpResolver {

    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");
    /** 16진·콜론·점(IPv4 꼬리)·영역 표시(%)만. 콜론이 반드시 있다 */
    private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*(%[0-9A-Za-z_.\\-]+)?");

    private ClientIpResolver() {
    }

    public static String resolve(HttpServletRequest request) {
        return normalize(request.getRemoteAddr());
    }

    static String normalize(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.isBlank()) {
            return "unknown";
        }
        String s = remoteAddr.trim();
        if (s.startsWith("[") && s.endsWith("]")) {
            s = s.substring(1, s.length() - 1);
        }
        if (IPV4.matcher(s).matches()) {
            return ipv4(s);   // InetAddress를 쓰지 않는다(잘못된 옥텟이면 이름 조회로 넘어갈 수 있으므로)
        }
        if (!IPV6.matcher(s).matches()) {
            return "raw:" + s;
        }
        try {
            // 콜론이 있는 문자열은 IPv6 리터럴로만 해석하고, 형식이 틀리면 이름 조회 없이 UnknownHostException이다
            return InetAddress.getByName(s).getHostAddress();
        } catch (UnknownHostException e) {
            return "raw:" + s;
        }
    }

    private static String ipv4(String s) {
        String[] parts = s.split("\\.");
        StringBuilder out = new StringBuilder();
        for (String p : parts) {
            int v = Integer.parseInt(p);
            if (v > 255) {
                return "raw:" + s;
            }
            if (!out.isEmpty()) {
                out.append('.');
            }
            out.append(v);
        }
        return out.toString();
    }
}
