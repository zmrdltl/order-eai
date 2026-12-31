package eai.parser;

import java.io.Serial;

/** 응답과 로그에 표시할 수 있는 순번, 규격에 있는 필드명과 사유만 담는다. */
public final class InvalidOrderXml extends IllegalArgumentException {
    @Serial
    private static final long serialVersionUID = 1L;

    InvalidOrderXml(String message) {
        super(message);
    }
}
