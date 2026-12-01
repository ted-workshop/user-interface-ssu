package kr.ac.ssu.qletter.home;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import kr.ac.ssu.qletter.common.UtcTime;

/** 서버의 UTC 시각을 기기 시간대와 해당 시각의 UTC 차이로 보여 줘요. */
final class HomeTime {
  private HomeTime() {}

  static String format(String value, TimeZone zone) {
    SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss XXX", Locale.ROOT);
    format.setTimeZone(zone);
    return format.format(new Date(UtcTime.parseMillis(value)));
  }
}
