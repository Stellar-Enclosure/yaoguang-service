package top.egon.cola.component.yaoguang.admin.auth.tianquan;

import org.springframework.http.HttpStatus;

/**
 * Exception thrown when validating an opaque Tianquan session bearer token fails.
 */
public class YaoguangTianquanSessionException extends RuntimeException {

    private final HttpStatus status;

    public YaoguangTianquanSessionException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public static YaoguangTianquanSessionException unauthorized(String message) {
        return new YaoguangTianquanSessionException(HttpStatus.UNAUTHORIZED, message);
    }

    public static YaoguangTianquanSessionException forbidden(String message) {
        return new YaoguangTianquanSessionException(HttpStatus.FORBIDDEN, message);
    }
}
