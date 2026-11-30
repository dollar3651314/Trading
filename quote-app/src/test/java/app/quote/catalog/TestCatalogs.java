package app.quote.catalog;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 测试用：按迁移 V48（交易端）同样的时区和时段造一份报价服务的品种表，不连数据库。
 * 时段：{星期 1～7, 开始分钟, 结束分钟}，按品种的当地时间。
 */
public final class TestCatalogs {

  private TestCatalogs() {}

  /** 纽约时间的指数 / XTIUSD：周日 18:00 开、周一到周四每天 17:00～18:00 休市、周五 16:00 收 */
  public static List<int[]> nyIndex() {
    List<int[]> out = new ArrayList<>();
    out.add(new int[] {7, 1080, 1440});
    for (int d = 1; d <= 4; d++) {
      out.add(new int[] {d, 0, 1020});
      out.add(new int[] {d, 1080, 1440});
    }
    out.add(new int[] {5, 0, 960});
    return out;
  }

  /** 黄金、白银：纽约时间周日 17:00 开、周一到周四每天 17:00～18:00 休市、周五 16:00 收（冬天 UTC 和以前一样） */
  public static List<int[]> nyMetal() {
    List<int[]> out = new ArrayList<>();
    out.add(new int[] {7, 1020, 1440});
    for (int d = 1; d <= 4; d++) {
      out.add(new int[] {d, 0, 1020});
      out.add(new int[] {d, 1080, 1440});
    }
    out.add(new int[] {5, 0, 960});
    return out;
  }

  /** 美股：纽约时间周一到周五 09:30～16:00 */
  public static List<int[]> nyStock() {
    List<int[]> out = new ArrayList<>();
    for (int d = 1; d <= 5; d++) out.add(new int[] {d, 570, 960});
    return out;
  }

  /** HK50：香港时间（V48） */
  public static List<int[]> hk50() {
    List<int[]> out = new ArrayList<>();
    for (int d = 1; d <= 5; d++) for (int[] r : new int[][] {{420, 525}, {555, 750}, {780, 990}, {1035, 1440}}) out.add(new int[] {d, r[0], r[1]});
    for (int d = 2; d <= 5; d++) out.add(new int[] {d, 0, 300});
    out.add(new int[] {6, 0, 240});
    return out;
  }

  /** AUS200：悉尼时间（V48） */
  public static List<int[]> aus200() {
    List<int[]> out = new ArrayList<>();
    for (int d = 1; d <= 5; d++) for (int[] r : new int[][] {{600, 990}, {1030, 1440}}) out.add(new int[] {d, r[0], r[1]});
    for (int d = 2; d <= 5; d++) out.add(new int[] {d, 0, 420});
    out.add(new int[] {6, 0, 360});
    return out;
  }

  /** symbols：品种 → {类别, 时区, 时段} */
  public static SymbolCatalog of(Map<String, Object[]> symbols) {
    CatalogRepository repo = mock(CatalogRepository.class);
    List<QuoteSymbol> syms = new ArrayList<>();
    List<CatalogRepository.SessionRow> sessions = new ArrayList<>();
    Map<String, String> zones = new java.util.HashMap<>();
    symbols.forEach((code, v) -> {
      syms.add(new QuoteSymbol(code, (String) v[0], 2, null));
      zones.put(code, (String) v[1]);
      @SuppressWarnings("unchecked")
      List<int[]> rows = (List<int[]>) v[2];
      for (int[] r : rows) sessions.add(new CatalogRepository.SessionRow(code, r[0], r[1], r[2]));
    });
    when(repo.symbols()).thenReturn(syms);
    when(repo.sessions()).thenReturn(sessions);
    when(repo.holidays(any())).thenReturn(List.of());
    when(repo.zones()).thenReturn(zones);
    return new SymbolCatalog(repo, Clock.fixed(Instant.parse("2026-11-30T00:00:00Z"), ZoneOffset.UTC));
  }

  /** 和 V48 一样的一份：US30、XTIUSD（纽约）、AAPL（纽约）、HK50（香港）、AUS200（悉尼）、EURUSD（UTC，照旧） */
  public static SymbolCatalog v48() {
    List<int[]> fx = new ArrayList<>();
    fx.add(new int[] {7, 1320, 1440});
    for (int d = 1; d <= 4; d++) fx.add(new int[] {d, 0, 1440});
    fx.add(new int[] {5, 0, 1260});
    return of(Map.of("US30", new Object[] {"index", "America/New_York", nyIndex()}, "XTIUSD", new Object[] {"energy", "America/New_York", nyIndex()},
        "AAPL", new Object[] {"stock", "America/New_York", nyStock()}, "HK50", new Object[] {"index", "Asia/Hong_Kong", hk50()},
        "AUS200", new Object[] {"index", "Australia/Sydney", aus200()}, "EURUSD", new Object[] {"fx", "UTC", fx},
        "XAUUSD", new Object[] {"metal", "America/New_York", nyMetal()}));
  }
}
