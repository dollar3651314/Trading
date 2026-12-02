package app.trading.common.error;

/** 业务错误：带错误码，接口层统一翻译成客户能看懂的原因（不暴露内部信息）。 */
public class BizException extends RuntimeException {

  private final String code;
  private final java.util.Map<String, String> details;

  public BizException(String code, String message) {
    this(code, message, null);
  }

  /** details：给客户端显示用的数值（例如外汇限额的上限和还能下多少，12/02），接口原样放进 {@code details}；不放内部信息 */
  public BizException(String code, String message, java.util.Map<String, String> details) {
    super(message);
    this.code = code;
    this.details = details == null || details.isEmpty() ? null : java.util.Map.copyOf(details);
  }

  public String code() {
    return code;
  }

  /** 没有时为空 */
  public java.util.Map<String, String> details() {
    return details;
  }
}
