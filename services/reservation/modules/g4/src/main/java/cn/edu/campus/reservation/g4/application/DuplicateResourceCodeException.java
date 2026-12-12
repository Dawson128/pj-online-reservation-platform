package cn.edu.campus.reservation.g4.application;

/** 编号已被占用；入口映射 409 DUPLICATE_CODE。 */
public class DuplicateResourceCodeException extends RuntimeException {

    private final String code;

    public DuplicateResourceCodeException(String code) {
        super("编号已存在：" + code);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
