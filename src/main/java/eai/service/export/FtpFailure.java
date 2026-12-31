package eai.service.export;

import static eai.service.export.Upload.Outcome.NOT_STARTED;
import static eai.service.export.Upload.Outcome.UNCERTAIN;

import java.util.function.Consumer;

// 업로드 요청 이후에는 서버가 명시적으로 거절했을 때만 같은 파일을 다시 보낼 수 있다.
enum FtpFailure {
    CONNECT_FAILED(NOT_STARTED, "FTP 서버에 연결하지 못했습니다."),
    LOGIN_FAILED(NOT_STARTED, "FTP 로그인에 실패했습니다."),
    TYPE_FAILED(NOT_STARTED, "바이너리 전송 모드를 설정하지 못했습니다."),
    DIRECTORY_FAILED(NOT_STARTED, "업로드 폴더로 이동하지 못했습니다."),
    LIST_FAILED(NOT_STARTED, "전송 전에 파일 목록을 읽지 못했습니다."),
    RECEIPT_FOUND(UNCERTAIN, "같은 접수번호가 있는 파일을 발견해 전송을 중단했습니다."),
    STORE_REJECTED(NOT_STARTED, "서버가 업로드 요청을 거절했습니다."),
    STORE_FAILED(UNCERTAIN, "서버가 업로드 요청을 수락했는지 확인하지 못했습니다."),
    WRITE_FAILED(UNCERTAIN, "CSV 전송을 마치지 못했습니다."),
    ACK_FAILED(UNCERTAIN, "서버에서 업로드 완료 응답을 받지 못했습니다."),
    VERIFY_FAILED(UNCERTAIN, "업로드 후 파일 목록에서 전송 결과를 확인하지 못했습니다.");

    private final Upload.Outcome outcome;
    private final String message;

    FtpFailure(Upload.Outcome outcome, String message) {
        this.outcome = outcome;
        this.message = message;
    }

    Upload.Outcome report(Consumer<String> audit, String receipt) {
        audit.accept("export " + receipt + " FTP_" + name() + " " + message);
        return outcome;
    }
}
