package app.trading.market.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import app.trading.market.MarketProperties;
import app.trading.market.api.MarketApi;
import app.trading.market.quote.QuoteProcessor;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * 12/01 生产冒烟（0b71bb2 部署后）："官网公开行情不显示价格"失败一次：trading-app 刚重启、还没收到报价服务的模式时，
 * pricesHidden 按"不是 live"算成 false（fail open）。现在连报价服务、不知道模式时也隐藏（fail closed），这时的结果不缓存；
 * 知道是模拟模式（测试环境）马上显示示例行情；明确 FX_PUBLIC_QUOTES_SOURCE=live 时不隐藏；不连报价服务（后端测试直接喂报价）照旧。
 * 只测判断和缓存（品种表为空，不涉及价格计算；价格字段见 PublicQuoteControllerTest、PublicQuotesHiddenTest）。
 */
class PublicQuotesModeUnknownTest {

  final QuoteProcessor processor = mock(QuoteProcessor.class);
  final MarketApi market = mock(MarketApi.class);
  final Clock clock = Clock.fixed(Instant.parse("2026-12-01T09:00:00Z"), ZoneOffset.UTC);

  PublicQuoteController controller(String marketSource, String publicSource) {
    MarketProperties mp = new MarketProperties(marketSource, Duration.ofSeconds(5), Duration.ofSeconds(3), Duration.ofMillis(500), Map.of());
    return new PublicQuoteController(market, processor, new PublicQuoteProperties(List.of(), Duration.ofSeconds(1), publicSource), clock, mp);
  }

  @Test
  void 连报价服务_还不知道模式时隐藏价格_不缓存_知道是模拟模式马上显示() {
    PublicQuoteController c = controller("remote", null);
    when(processor.quoteMode()).thenReturn(Optional.empty());
    assertThat(c.current().pricesHidden()).as("刚重启、还没收到报价服务的模式").isTrue();
    // 同一秒内（缓存 1 秒）收到 hello：模拟模式（测试环境）——不能沿用刚才隐藏的结果
    when(processor.quoteMode()).thenReturn(Optional.of("simulated"));
    assertThat(c.current().pricesHidden()).as("测试环境照旧显示示例行情").isFalse();
  }

  @Test
  void 连报价服务_live模式隐藏_明确FX_PUBLIC_QUOTES_SOURCE_live时不隐藏() {
    when(processor.quoteMode()).thenReturn(Optional.of("live"));
    assertThat(controller("remote", null).current().pricesHidden()).isTrue();
    assertThat(controller("remote", "live").current().pricesHidden()).isFalse();
    when(processor.quoteMode()).thenReturn(Optional.empty());
    assertThat(controller("remote", "live").current().pricesHidden()).as("明确打开公开展示：不用等模式").isFalse();
  }

  @Test
  void 不连报价服务_没有模式可等_照旧不隐藏() {
    when(processor.quoteMode()).thenReturn(Optional.empty());
    assertThat(controller("none", null).current().pricesHidden()).isFalse();
  }
}
