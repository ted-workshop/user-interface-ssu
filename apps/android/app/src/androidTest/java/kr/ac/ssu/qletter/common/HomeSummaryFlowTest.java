package kr.ac.ssu.qletter.common;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.*;
import static androidx.test.espresso.assertion.ViewAssertions.*;
import static androidx.test.espresso.matcher.ViewMatchers.*;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.*;

import android.graphics.Bitmap;
import android.os.Build;
import androidx.lifecycle.Lifecycle;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.io.FileOutputStream;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import kr.ac.ssu.qletter.R;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** 기기 안의 HTTP 서버만 사용해요. Gemini·SMTP 성공을 대신하는 검사는 아니에요. */
@RunWith(AndroidJUnit4.class)
public class HomeSummaryFlowTest {
  private static final String REQUEST = "11111111-1111-4111-8111-111111111111";
  private static final String REPORT = "22222222-2222-4222-8222-222222222222";
  private static final String CHECK = "33333333-3333-4333-8333-333333333333";
  private static final String NEXT_CHECK = "44444444-4444-4444-8444-444444444444";
  private static final String VIDEO = "https://www.youtube.com/watch?v=jNQXAC9IVRw";
  private MockWebServer server;
  private TestApi api;
  private TimeZone originalZone;
  private volatile String status = "queued";
  private volatile boolean accepted;
  private volatile boolean readFailure;
  private volatile boolean homeFailure;
  private volatile boolean checkCompleted;
  private volatile boolean lostSubmission;
  private volatile boolean submitLimited;
  private volatile boolean checkLimited;
  private volatile boolean historyLimited;
  private volatile boolean channelOrigin;
  private volatile int homeRetrySeconds;
  private volatile String retryBody;
  private final AtomicInteger submissions = new AtomicInteger();
  private final AtomicInteger retries = new AtomicInteger();
  private final AtomicInteger reads = new AtomicInteger();
  private final AtomicInteger checks = new AtomicInteger();
  private final AtomicInteger dashboards = new AtomicInteger();
  private final AtomicInteger histories = new AtomicInteger();

  @Before
  public void 로컬_서버와_테스트_세션을_준비해요() throws Exception {
    originalZone = TimeZone.getDefault();
    if (Build.VERSION.SDK_INT >= 37)
      InstrumentationRegistry.getInstrumentation()
          .getUiAutomation()
          .grantRuntimePermission(
              InstrumentationRegistry.getInstrumentation().getTargetContext().getPackageName(),
              "android.permission.ACCESS_LOCAL_NETWORK");
    server = new MockWebServer();
    server.setDispatcher(
        new Dispatcher() {
          @Override
          public MockResponse dispatch(RecordedRequest request) {
            String path = request.getRequestUrl().encodedPath();
            if (path.equals("/v1/me")) return json("{\"nickname\":\"홈요약검증\"}");
            if (path.equals("/v1/dashboard")) {
              dashboards.incrementAndGet();
              if (homeFailure)
                return json("{}").setResponseCode(503).addHeader("Retry-After", homeRetrySeconds);
              return json(
                  "{\"recentReports\":["
                      + report(false)
                      + "],\"activeChannelCount\":2,\"summaryCounts\":{\"queued\":1,\"running\":0,\"failed\":0},\"deliveryCounts\":{\"pending\":0,\"failed\":1},\"lastCheckedAt\":\"2026-11-30T06:34:46.000Z\",\"nextCheckAt\":\"2026-11-30T07:34:46.000Z\"}");
            }
            if (path.equals("/v1/reports/" + REPORT)) return json(report(true));
            // #90에서 상세에 붙인 댓글 영역도 정상 응답으로 열어요.
            if (path.equals("/v1/reports/" + REPORT + "/comments"))
              return json("{\"items\":[],\"nextCursor\":null}");
            if (path.equals("/v1/summary-requests") && request.getMethod().equals("POST")) {
              submissions.incrementAndGet();
              if (submitLimited) return limited();
              accepted = true;
              if (lostSubmission)
                return json("{\"error\":{\"code\":\"INTERNAL_ERROR\"}}").setResponseCode(500);
              return json(summary()).setResponseCode(202).setBodyDelay(200, TimeUnit.MILLISECONDS);
            }
            if (path.equals("/v1/summary-requests")) {
              histories.incrementAndGet();
              if (historyLimited) return limited();
              return json("{\"items\":[" + (accepted ? summary() : "") + "],\"nextCursor\":null}");
            }
            if (path.equals("/v1/summary-requests/" + REQUEST + "/retry")) {
              retryBody = request.getBody().readUtf8();
              retries.incrementAndGet();
              status = "queued";
              return json(summary()).setResponseCode(202);
            }
            if (path.equals("/v1/summary-requests/" + REQUEST)) {
              reads.incrementAndGet();
              if (readFailure)
                return json("{\"error\":{\"code\":\"RATE_LIMITED\"}}")
                    .setResponseCode(429)
                    .addHeader("Retry-After", "8");
              return json(summary());
            }
            if (path.equals("/v1/channel-checks")) {
              checks.incrementAndGet();
              if (checkLimited) return limited();
              return json(check(CHECK, "queued", null)).setResponseCode(202);
            }
            if (path.equals("/v1/channel-checks/" + CHECK))
              return json(
                  check(
                      CHECK,
                      checkCompleted ? "completed" : "running",
                      checkCompleted ? NEXT_CHECK : null));
            if (path.equals("/v1/channel-checks/" + NEXT_CHECK))
              return json(check(NEXT_CHECK, "completed", null));
            return json("{}").setResponseCode(404);
          }
        });
    server.start();
    api = new TestApi(server.getPort());
  }

  @After
  public void 테스트_세션과_서버를_정리해요() throws Exception {
    if (originalZone != null) TimeZone.setDefault(originalZone);
    if (api != null) api.close();
    if (server != null) server.shutdown();
  }

  @Test
  public void 접수는_한번만_하고_회전과_탭_왕복_뒤_완료_리포트를_읽어요() throws Exception {
    TimeZone.setDefault(TimeZone.getTimeZone("Asia/Seoul"));
    try (ActivityScenario<MainActivity> screen = ActivityScenario.launch(MainActivity.class)) {
      await(
          () ->
              onView(withId(R.id.home_counts))
                  .check(matches(withText(containsString("활성 채널 2개")))));
      onView(withId(R.id.home_check_times))
          .check(matches(withText(containsString("2026-11-30 15:34:46 +09:00"))));
      capture("home-success");
      onView(withText("로컬 확인 리포트")).perform(scrollTo(), click());
      await(
          () ->
              onView(withId(R.id.detail_body)).check(matches(withText(containsString("확인용 본문")))));
      screen.recreate();
      await(() -> onView(withId(R.id.report_back)).check(matches(withText("← 홈"))));
      capture("home-report-back");
      onView(withId(R.id.report_back)).perform(click());
      await(() -> onView(withId(R.id.home_title)).check(matches(isDisplayed())));
      onView(withId(R.id.tab_summary)).perform(click());
      capture("summary-initial");
      onView(withId(R.id.summary_url)).perform(replaceText(VIDEO), closeSoftKeyboard());
      onView(withId(R.id.summary_submit)).perform(scrollTo(), click());
      await(
          () ->
              onView(withId(R.id.summary_status))
                  .check(matches(withText(R.string.summary_queued))));
      screen.recreate();
      onView(withId(R.id.summary_status)).perform(scrollTo());
      capture("summary-queued");
      onView(withId(R.id.tab_home)).perform(click());
      onView(withId(R.id.tab_summary)).perform(click());
      assertEquals(1, submissions.get());
      status = "completed";
      await(
          () ->
              onView(withId(R.id.summary_status))
                  .check(matches(withText(R.string.summary_completed))));
      onView(withId(R.id.summary_status)).perform(scrollTo());
      capture("summary-completed");
      onView(withId(R.id.summary_read)).perform(scrollTo(), click());
      await(
          () ->
              onView(withId(R.id.detail_body)).check(matches(withText(containsString("확인용 본문")))));
      onView(withId(R.id.report_back)).check(matches(withText("← 요약")));
      capture("summary-report-back");
      onView(withId(R.id.report_back)).perform(click());
      await(
          () ->
              onView(withId(R.id.summary_status))
                  .check(matches(withText(R.string.summary_completed))));
      assertEquals(1, submissions.get());
    }
  }

  @Test
  public void 상태_조회_오류는_GET으로_복구하고_분석_재시도에_관찰한_번호를_보내요() throws Exception {
    accepted = true;
    status = "failed";
    try (ActivityScenario<MainActivity> screen = ActivityScenario.launch(MainActivity.class)) {
      onView(withId(R.id.tab_summary)).perform(click());
      await(
          () ->
              onView(withId(R.id.summary_status))
                  .check(matches(withText(R.string.summary_failed))));
      onView(withId(R.id.summary_status)).perform(scrollTo());
      capture("summary-failed");
      readFailure = true;
      onView(withId(R.id.summary_refresh)).perform(scrollTo(), click());
      await(() -> assertEquals(1, reads.get()));
      await(
          () ->
              onView(withId(R.id.summary_error))
                  .check(matches(withText(R.string.summary_rate_limit))));
      onView(withId(R.id.summary_error)).perform(scrollTo());
      capture("summary-read-error");
      onView(withId(R.id.summary_refresh)).check(matches(not(isEnabled())));
      screen.moveToState(Lifecycle.State.CREATED);
      Thread.sleep(8500);
      assertEquals(1, reads.get());
      assertEquals(0, retries.get());
      readFailure = false;
      screen.moveToState(Lifecycle.State.RESUMED);
      onView(withId(R.id.summary_refresh)).perform(scrollTo(), click());
      await(() -> assertEquals(2, reads.get()));
      onView(withId(R.id.summary_retry)).perform(scrollTo(), click());
      await(() -> assertEquals(1, retries.get()));
      assertEquals("{\"attempt\":1}", retryBody);
      assertEquals(0, submissions.get());
      onView(withId(R.id.summary_status)).perform(scrollTo());
      capture("summary-retry");
    }
  }

  @Test
  public void 접수_응답을_잃으면_목록으로_복구하고_로그아웃_뒤_개인_내용을_남기지_않아요() throws Exception {
    lostSubmission = true;
    try (ActivityScenario<MainActivity> screen = ActivityScenario.launch(MainActivity.class)) {
      onView(withId(R.id.tab_summary)).perform(click());
      onView(withId(R.id.summary_url)).perform(replaceText(VIDEO), closeSoftKeyboard());
      onView(withId(R.id.summary_submit)).perform(scrollTo(), click());
      await(
          () ->
              onView(withId(R.id.summary_error))
                  .check(matches(withText(R.string.summary_submit_unknown))));
      onView(withId(R.id.summary_refresh)).perform(scrollTo(), click());
      await(
          () ->
              onView(withId(R.id.summary_status))
                  .check(matches(withText(R.string.summary_queued))));
      assertEquals(1, submissions.get());
      QletterApplication app =
          (QletterApplication)
              InstrumentationRegistry.getInstrumentation()
                  .getTargetContext()
                  .getApplicationContext();
      app.sessions().clear();
      await(() -> onView(withId(R.id.login_email)).check(matches(isDisplayed())));
      onView(withId(R.id.summary_status)).check(doesNotExist());
    }
  }

  @Test
  public void 홈_조회는_확인을_접수하지_않고_명시적_확인만_연속_작업을_조회해요() throws Exception {
    homeFailure = true;
    try (ActivityScenario<MainActivity> screen = ActivityScenario.launch(MainActivity.class)) {
      await(
          () -> onView(withId(R.id.home_error)).check(matches(withText(R.string.home_load_error))));
      onView(withId(R.id.home_error)).perform(scrollTo()).check(matches(isDisplayed()));
      capture("home-error");
      homeFailure = false;
      onView(withId(R.id.home_refresh)).perform(scrollTo(), click());
      await(
          () ->
              onView(withId(R.id.home_counts))
                  .check(matches(withText(containsString("활성 채널 2개")))));
      assertEquals(0, checks.get());
      onView(withId(R.id.home_check)).perform(scrollTo(), click());
      await(
          () ->
              onView(withId(R.id.home_check_status))
                  .check(matches(withText(R.string.home_check_pending))));
      screen.recreate();
      checkCompleted = true;
      await(
          () ->
              onView(withId(R.id.home_check_status))
                  .check(matches(withText(R.string.home_check_complete))));
      assertEquals(1, checks.get());
      onView(withId(R.id.home_check_status)).perform(scrollTo());
      capture("home-check-completed");
      onView(withId(R.id.home_check)).check(matches(not(isEnabled())));
      // 조회 완료 뒤에는 입력·탭 이동 없이 60초 만료만으로 버튼이 다시 켜져야 해요.
      await(() -> onView(withId(R.id.home_check)).check(matches(isEnabled())), 70);
      assertEquals(1, checks.get());
      onView(withId(R.id.home_check)).perform(scrollTo());
      capture("home-check-ready");
    }
  }

  @Test
  public void 채널_확인_제한이_끝나면_버튼만_켜고_자동_접수하지_않아요() throws Exception {
    checkLimited = true;
    try (ActivityScenario<MainActivity> screen = ActivityScenario.launch(MainActivity.class)) {
      await(() -> onView(withId(R.id.home_check)).check(matches(isEnabled())));
      onView(withId(R.id.home_check)).perform(scrollTo(), click());
      await(
          () ->
              onView(withId(R.id.home_check_error))
                  .check(matches(withText(R.string.home_check_rate_limit))));
      onView(withId(R.id.home_check)).check(matches(not(isEnabled())));
      checkLimited = false;
      await(() -> onView(withId(R.id.home_check)).check(matches(isEnabled())));
      assertEquals(1, checks.get());
      onView(withId(R.id.home_check)).perform(scrollTo(), click());
      await(() -> assertEquals(2, checks.get()));
    }
  }

  @Test
  public void 진행_요청이_없어도_접수_제한이_끝나면_같은_입력으로_다시_누를_수_있어요() throws Exception {
    submitLimited = true;
    try (ActivityScenario<MainActivity> screen = ActivityScenario.launch(MainActivity.class)) {
      onView(withId(R.id.tab_summary)).perform(click());
      onView(withId(R.id.summary_url)).perform(replaceText(VIDEO), closeSoftKeyboard());
      onView(withId(R.id.summary_submit)).perform(scrollTo(), click());
      await(
          () ->
              onView(withId(R.id.summary_error))
                  .check(matches(withText(R.string.summary_rate_limit))));
      onView(withId(R.id.summary_submit)).check(matches(not(isEnabled())));
      screen.recreate();
      onView(withId(R.id.summary_submit)).check(matches(not(isEnabled())));
      capture("summary-submit-wait");
      submitLimited = false;
      await(() -> onView(withId(R.id.summary_submit)).check(matches(isEnabled())));
      assertEquals(1, submissions.get());
      onView(withId(R.id.summary_url)).check(matches(withText(VIDEO)));
      onView(withId(R.id.summary_submit)).perform(scrollTo(), click());
      await(
          () ->
              onView(withId(R.id.summary_status))
                  .check(matches(withText(R.string.summary_queued))));
      assertEquals(2, submissions.get());
    }
  }

  @Test
  public void 새로고침_대기에는_버튼을_끄고_만료_뒤_사용자가_다시_조회해요() throws Exception {
    homeFailure = true;
    homeRetrySeconds = 8;
    try (ActivityScenario<MainActivity> screen = ActivityScenario.launch(MainActivity.class)) {
      await(
          () -> onView(withId(R.id.home_error)).check(matches(withText(R.string.home_load_error))));
      onView(withId(R.id.home_refresh)).check(matches(not(isEnabled())));
      capture("home-refresh-wait");
      homeFailure = false;
      await(() -> onView(withId(R.id.home_refresh)).check(matches(isEnabled())));
      assertEquals(1, dashboards.get());
      onView(withId(R.id.home_refresh)).perform(scrollTo(), click());
      await(() -> assertEquals(2, dashboards.get()));
      historyLimited = true;
      onView(withId(R.id.tab_summary)).perform(click());
      await(
          () ->
              onView(withId(R.id.summary_history_error))
                  .check(matches(withText(R.string.summary_rate_limit))));
      onView(withId(R.id.summary_history_refresh)).check(matches(not(isEnabled())));
      onView(withId(R.id.summary_history_error)).perform(scrollTo());
      capture("summary-history-wait");
      await(() -> onView(withId(R.id.summary_history_refresh)).check(matches(isEnabled())));
      assertEquals(1, histories.get());
      onView(withId(R.id.summary_history_refresh)).perform(scrollTo(), click());
      await(() -> onView(withId(R.id.summary_history_refresh)).check(matches(not(isEnabled()))));
      await(() -> assertEquals(2, histories.get()));
      await(
          () ->
              onView(withId(R.id.summary_history_error))
                  .check(matches(withEffectiveVisibility(Visibility.VISIBLE))));
      historyLimited = false;
      // 화면을 떠나 있는 동안 만료돼도 복귀 시 현재 시각으로 판단해요.
      screen.moveToState(Lifecycle.State.CREATED);
      Thread.sleep(8500);
      assertEquals(2, histories.get());
      screen.moveToState(Lifecycle.State.RESUMED);
      await(() -> onView(withId(R.id.summary_history_refresh)).check(matches(isEnabled())));
      assertEquals(3, histories.get());
      onView(withId(R.id.summary_history_refresh)).perform(scrollTo(), click());
      await(() -> assertEquals(4, histories.get()));
    }
  }

  @Test
  public void 요약_탭으로_돌아오면_그사이_생긴_채널_요청을_받아요() throws Exception {
    try (ActivityScenario<MainActivity> screen = ActivityScenario.launch(MainActivity.class)) {
      onView(withId(R.id.tab_summary)).perform(click());
      await(() -> onView(withId(R.id.summary_empty)).check(matches(isDisplayed())));
      assertEquals(1, histories.get());
      onView(withId(R.id.tab_home)).perform(click());
      accepted = true;
      status = "completed";
      channelOrigin = true;
      onView(withId(R.id.tab_summary)).perform(click());
      await(
          () ->
              onView(withId(R.id.summary_status))
                  .check(matches(withText(R.string.summary_completed))));
      onView(withText("완료 · 채널 자동")).perform(scrollTo()).check(matches(isDisplayed()));
      assertEquals(2, histories.get());
      assertEquals(0, submissions.get());
    }
  }

  private String summary() {
    return "{\"id\":\""
        + REQUEST
        + "\",\"videoId\":\"jNQXAC9IVRw\",\"url\":\""
        + VIDEO
        + "\",\"origin\":\""
        + (channelOrigin ? "channel" : "direct")
        + "\",\"status\":\""
        + status
        + "\",\"attempt\":1,\"reportId\":"
        + (status.equals("completed") ? "\"" + REPORT + "\"" : "null")
        + ",\"failureCode\":"
        + (status.equals("failed") ? "\"temporary\"" : "null")
        + ",\"retryable\":"
        + status.equals("failed")
        + "}";
  }

  private static String check(String id, String status, String next) {
    return "{\"id\":\""
        + id
        + "\",\"status\":\""
        + status
        + "\",\"nextCheckId\":"
        + (next == null ? "null" : "\"" + next + "\"")
        + ",\"channels\":[]}";
  }

  private static String report(boolean detail) {
    return "{\"id\":\""
        + REPORT
        + "\",\"title\":\"로컬 확인 리포트\",\"channelName\":\"확인용 채널\",\"channelUrl\":null,\"videoId\":\"jNQXAC9IVRw\",\"timestampVerification\":\"unverified\",\"createdAt\":\"2026-11-25T00:00:00Z\",\"viewerContext\":{\"origin\":\"direct\",\"deliveryStatus\":\"not_applicable\",\"savedAt\":\"2026-11-25T00:00:00Z\"}"
        + (detail ? ",\"bodyMarkdown\":\"# 확인용 본문\"" : "")
        + "}";
  }

  private static MockResponse json(String text) {
    return new MockResponse().setHeader("Content-Type", "application/json").setBody(text);
  }

  private static MockResponse limited() {
    return json("{\"error\":{\"code\":\"RATE_LIMITED\"}}")
        .setResponseCode(429)
        .addHeader("Retry-After", "8");
  }

  private static void await(Runnable assertion) throws Exception {
    await(assertion, 20);
  }

  private static void await(Runnable assertion, long seconds) throws Exception {
    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
    while (true) {
      try {
        assertion.run();
        return;
      } catch (AssertionError | androidx.test.espresso.NoMatchingViewException pending) {
        if (System.nanoTime() >= until) throw pending;
        Thread.sleep(50);
      }
    }
  }

  private static void capture(String name) throws Exception {
    InstrumentationRegistry.getInstrumentation().waitForIdleSync();
    // 뷰가 표시된 뒤에도 시작 창이 잠시 덮을 수 있어요. 단색 화면은 저장하지 않아요.
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    Bitmap image = InstrumentationRegistry.getInstrumentation().getUiAutomation().takeScreenshot();
    assertNotNull(image);
    while (!hasContent(image) && System.nanoTime() < deadline) {
      image.recycle();
      Thread.sleep(100);
      image = InstrumentationRegistry.getInstrumentation().getUiAutomation().takeScreenshot();
      assertNotNull(image);
    }
    try {
      assertTrue("앱 내용이 없는 단색 캡처예요: " + name, hasContent(image));
      File directory =
          new File(
              InstrumentationRegistry.getInstrumentation()
                  .getTargetContext()
                  .getExternalFilesDir(null),
              "home-summary-check");
      assertTrue(directory.isDirectory() || directory.mkdirs());
      try (FileOutputStream out = new FileOutputStream(new File(directory, name + ".png"))) {
        assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, out));
      }
    } finally {
      image.recycle();
    }
  }

  private static boolean hasContent(Bitmap image) {
    // 시스템 시계·탐색 막대가 아니라 앱 내용 영역에 서로 다른 픽셀이 있는지 확인해요.
    int color = image.getPixel(image.getWidth() / 2, image.getHeight() / 2);
    for (int y = image.getHeight() / 8; y < image.getHeight() * 7 / 8; y += 16) {
      for (int x = image.getWidth() / 8; x < image.getWidth() * 7 / 8; x += 16) {
        if (image.getPixel(x, y) != color) return true;
      }
    }
    return false;
  }
}
