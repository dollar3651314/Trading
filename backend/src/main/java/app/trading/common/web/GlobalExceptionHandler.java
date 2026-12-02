package app.trading.common.web;

import app.trading.common.error.BizException;
import app.trading.common.error.RetryLaterException;
import app.trading.common.error.ValidationException;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** 把异常翻译成统一的 {@link ApiError}；内部错误不把细节返回给客户。 */
@RestControllerAdvice
public class GlobalExceptionHandler {

  private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

  /** 错误码对应的 HTTP 状态；没有列出的业务错误一律 400 */
  private static final Map<String, HttpStatus> STATUS = Map.ofEntries(
      Map.entry("UNAUTHORIZED", HttpStatus.UNAUTHORIZED),
      Map.entry("USER_FROZEN", HttpStatus.FORBIDDEN),
      // 第一阶段只走 Telegram（TB-33）：注册、邮箱登录、忘记密码关闭
      Map.entry("TELEGRAM_ONLY", HttpStatus.FORBIDDEN),
      // TB-1：TG 客户提现默认关（telegram.withdraw.enabled）
      Map.entry("TG_WITHDRAW_DISABLED", HttpStatus.FORBIDDEN),
      Map.entry("SIGNUP_ALL_LOCKED", HttpStatus.CONFLICT),
      Map.entry("FORBIDDEN", HttpStatus.FORBIDDEN),
      Map.entry("TEST_ADMIN_FORBIDDEN", HttpStatus.FORBIDDEN),
      Map.entry("IP_NOT_ALLOWED", HttpStatus.FORBIDDEN),
      Map.entry("ACCOUNT_DISABLED", HttpStatus.FORBIDDEN),
      Map.entry("PASSWORD_CHANGE_REQUIRED", HttpStatus.FORBIDDEN),
      Map.entry("LOGIN_LOCKED", HttpStatus.TOO_MANY_REQUESTS),
      Map.entry("CODE_TOO_FREQUENT", HttpStatus.TOO_MANY_REQUESTS),
      Map.entry("RATE_LIMITED", HttpStatus.TOO_MANY_REQUESTS),
      Map.entry("EMAIL_TAKEN", HttpStatus.CONFLICT),
      // 带版本号的配置被别人先改了（提现自动审批规则），刷新后再改
      Map.entry("CONFIG_CHANGED", HttpStatus.CONFLICT),
      // 钱包提供方暂时不通（拿不到充值地址等），稍后重试
      Map.entry("WALLET_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE),
      Map.entry("QUOTE_SERVICE_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE),
      Map.entry("NOT_FOUND", HttpStatus.NOT_FOUND));

  @ExceptionHandler(BizException.class)
  public ResponseEntity<ApiError> biz(BizException e) {
    if (e instanceof RetryLaterException r) {
      // 太频繁：返回还要等多少秒（响应体和 Retry-After 头），客户端按它倒计时
      return ResponseEntity.status(STATUS.getOrDefault(e.code(), HttpStatus.TOO_MANY_REQUESTS))
          .header(HttpHeaders.RETRY_AFTER, String.valueOf(r.cooldownSeconds()))
          .body(new ApiError(e.code(), e.getMessage(), List.of(), r.cooldownSeconds()));
    }
    return ResponseEntity.status(STATUS.getOrDefault(e.code(), HttpStatus.BAD_REQUEST)).body(ApiError.of(e.code(), e.getMessage(), e.details()));
  }

  @ExceptionHandler(ValidationException.class)
  public ResponseEntity<ApiError> fields(ValidationException e) {
    var fields = e.fields().stream().map(f -> new ApiError.FieldError(f.field(), f.code())).toList();
    return ResponseEntity.badRequest().body(new ApiError("VALIDATION_FAILED", "请求字段不合法", fields));
  }

  @ExceptionHandler(MethodArgumentNotValidException.class)
  public ResponseEntity<ApiError> invalid(MethodArgumentNotValidException e) {
    var fields = e.getBindingResult().getFieldErrors().stream()
        .map(f -> new ApiError.FieldError(f.getField(), f.getDefaultMessage()))
        .toList();
    return ResponseEntity.badRequest().body(new ApiError("VALIDATION_FAILED", "请求字段不合法", fields));
  }

  @ExceptionHandler(HttpMessageNotReadableException.class)
  public ResponseEntity<ApiError> unreadable(HttpMessageNotReadableException e) {
    return ResponseEntity.badRequest().body(ApiError.of("BAD_REQUEST", "请求格式不正确"));
  }

  /** 参数类型不对（例如路径里的 ID 不是数字）：客户端的错误，返回 400，不当成内部错误记 ERROR 日志（安全审查 SEC-05） */
  @ExceptionHandler(TypeMismatchException.class)
  public ResponseEntity<ApiError> typeMismatch(TypeMismatchException e) {
    return ResponseEntity.badRequest().body(ApiError.of("BAD_REQUEST", "请求格式不正确"));
  }

  /** 框架自带状态码的错误（路径不存在 404、方法不支持 405 等）保持原状态码，不当成内部错误 */
  @ExceptionHandler(ErrorResponseException.class)
  public ResponseEntity<ApiError> framework(ErrorResponseException e) {
    return frameworkError(e);
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<ApiError> unexpected(Exception e) {
    if (e instanceof ErrorResponse er) return frameworkError(er);
    log.error("未处理的异常", e);
    return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(ApiError.of("INTERNAL_ERROR", "服务暂时不可用"));
  }

  private static ResponseEntity<ApiError> frameworkError(ErrorResponse e) {
    int status = e.getStatusCode().value();
    String code = status == 404 ? "NOT_FOUND" : status == 405 ? "METHOD_NOT_ALLOWED" : status == 413 ? "FILE_TOO_LARGE" : "BAD_REQUEST";
    return ResponseEntity.status(e.getStatusCode()).body(ApiError.of(code, "请求无法处理"));
  }
}
