package kr.ac.ssu.qletter.home;

import static org.junit.Assert.*;

import java.util.TimeZone;
import org.junit.Test;

public class HomeTimeTest {
  @Test
  public void 한국에서는_UTC보다_아홉_시간_뒤의_시각을_보여줘요() {
    assertEquals(
        "2026-11-30 15:34:46 +09:00",
        HomeTime.format("2026-11-30T06:34:46.000Z", TimeZone.getTimeZone("Asia/Seoul")));
    assertEquals(
        "2026-12-01 00:34:46 +09:00",
        HomeTime.format("2026-11-30T15:34:46Z", TimeZone.getTimeZone("Asia/Seoul")));
  }

  @Test
  public void 다른_시간대와_서머타임은_해당_날짜의_차이를_사용해요() {
    TimeZone zone = TimeZone.getTimeZone("America/Los_Angeles");
    assertEquals("2026-11-29 22:34:46 -08:00", HomeTime.format("2026-11-30T06:34:46Z", zone));
    assertEquals("2026-07-01 00:34:46 -07:00", HomeTime.format("2026-07-01T07:34:46Z", zone));
    assertEquals(
        "2026-11-30 06:34:46 Z",
        HomeTime.format("2026-11-30T06:34:46Z", TimeZone.getTimeZone("UTC")));
  }

  @Test
  public void 잘못된_날짜를_정상_시각으로_보여주지_않아요() {
    TimeZone zone = TimeZone.getTimeZone("Asia/Seoul");
    assertThrows(
        IllegalArgumentException.class, () -> HomeTime.format("2026-02-30T00:00:00Z", zone));
    assertThrows(IllegalArgumentException.class, () -> HomeTime.format("unknown", zone));
  }
}
