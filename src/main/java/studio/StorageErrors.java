package studio;

import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestControllerAdvice
public class StorageErrors {
    private static final Logger log = LoggerFactory.getLogger(StorageErrors.class);
    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Map<String,String>> unavailable(DataAccessException cause) {
        log.error("Storage operation failed", cause);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of("message", "存储暂不可用，请保留请求编号再试"));
    }
}
