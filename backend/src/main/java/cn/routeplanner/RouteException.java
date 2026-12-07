package cn.routeplanner;

import org.springframework.http.HttpStatus;

final class RouteException extends RuntimeException {
    final HttpStatus status;
    final String code;

    RouteException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    static RouteException bad(String message) {
        return new RouteException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", message);
    }

    static RouteException noRoute(String code, String message) {
        return new RouteException(HttpStatus.UNPROCESSABLE_CONTENT, code, message);
    }

    static RouteException limit() {
        return new RouteException(HttpStatus.SERVICE_UNAVAILABLE, "SEARCH_LIMIT",
                "搜索达到时间或访问状态上限。可缩小吸附范围、减少备选路线或调整服务端限额。");
    }

    static RouteException stateLimit(String engine, int limit) {
        return new RouteException(HttpStatus.SERVICE_UNAVAILABLE, "SEARCH_LIMIT",
                engine + "搜索达到本次 " + limit + " 个访问状态的上限。可减少备选路线，或分段规划较长行程。");
    }

    static RouteException timeout(String engine) {
        return new RouteException(HttpStatus.SERVICE_UNAVAILABLE, "SEARCH_LIMIT",
                engine + "搜索达到时间上限。可减少备选路线，或分段规划较长行程。");
    }
}
