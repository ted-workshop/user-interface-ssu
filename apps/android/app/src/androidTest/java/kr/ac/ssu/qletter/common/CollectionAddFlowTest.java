package kr.ac.ssu.qletter.common;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.Espresso.pressBack;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.swipeDown;
import static androidx.test.espresso.matcher.RootMatchers.isDialog;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.os.Build;
import android.os.SystemClock;
import android.view.View;
import android.widget.TextView;
import androidx.fragment.app.DialogFragment;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.RecyclerView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import java.io.File;
import java.io.FileOutputStream;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import kr.ac.ssu.qletter.R;
import kr.ac.ssu.qletter.collection.CollectionDetailFragment;
import kr.ac.ssu.qletter.collection.ReportCollection;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;

/** 공통 Activity에서 모음 담기·닫기·회전 뒤 목록 갱신을 확인해요. 서버는 기기 안에만 있어요. */
@RunWith(AndroidJUnit4.class)
public class CollectionAddFlowTest {
  private final CountDownLatch first = new CountDownLatch(1);
  private final CountDownLatch second = new CountDownLatch(1);
  private final List<String> saved = new CopyOnWriteArrayList<>(List.of("r0"));
  private final AtomicInteger puts = new AtomicInteger();
  private final AtomicInteger lists = new AtomicInteger();
  private volatile boolean failFirst;
  private MockWebServer server;
  private TestApi api;

  @BeforeClass
  public static void 로컬_네트워크_권한을_허용해요() {
    if (Build.VERSION.SDK_INT >= 37)
      InstrumentationRegistry.getInstrumentation()
          .getUiAutomation()
          .grantRuntimePermission(
              InstrumentationRegistry.getInstrumentation().getTargetContext().getPackageName(),
              "android.permission.ACCESS_LOCAL_NETWORK");
  }

  @Before
  public void 테스트_서버를_준비해요() throws Exception {
    server = new MockWebServer();
    server.setDispatcher(
        new Dispatcher() {
          @Override
          public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
            String path = request.getPath();
            if ("PUT".equals(request.getMethod())) {
              puts.incrementAndGet();
              String id = request.getRequestUrl().pathSegments().get(4);
              CountDownLatch gate = "n1".equals(id) ? first : second;
              if (!gate.await(12, TimeUnit.SECONDS)) return new MockResponse().setResponseCode(504);
              if ("n1".equals(id) && failFirst) return new MockResponse().setResponseCode(503);
              if (!saved.contains(id)) saved.add(id);
              return new MockResponse().setResponseCode(204);
            }
            if (path.startsWith("/v1/reports?")) return page(List.of("n1", "n2"));
            if (path.startsWith("/v1/collections/k1/reports?")) {
              lists.incrementAndGet();
              return page(saved);
            }
            if (path.startsWith("/v1/collections?"))
              return json(
                  "{\"items\":[{\"id\":\"k1\",\"name\":\"테스트 모음\",\"reportCount\":"
                      + saved.size()
                      + "}],\"nextCursor\":null}");
            return new MockResponse().setResponseCode(404);
          }
        });
    server.start();
    api = new TestApi(server.getPort());
  }

  @After
  public void 테스트_서버를_정리해요() throws Exception {
    first.countDown();
    second.countDown();
    if (api != null) api.close();
    if (server != null) server.shutdown();
  }

  @Test
  public void 담는_중_모든_닫기와_회전에도_결과를_잃지_않아요() throws Exception {
    try (ActivityScenario<MainActivity> screen = open()) {
      add(screen, 0);
      assertBlocked(screen);
      capture("collection-add-pending");
      screen.recreate();
      await(screen, activity -> sheet(activity) != null && sheet(activity).getView() != null);
      assertBlocked(screen);
      assertEquals(1, lists.get());
      assertEquals(1, puts.get());
      first.countDown();
      await(screen, activity -> done(activity).isEnabled());
      closeAndCheck(screen, 2);
      capture("collection-add-completed");
    }
  }

  @Test
  public void 한_건이_성공해도_마지막_담기가_끝날_때까지_닫지_않아요() throws Exception {
    try (ActivityScenario<MainActivity> screen = open()) {
      add(screen, 0);
      add(screen, 1);
      first.countDown();
      await(screen, activity -> "담음".equals(addButton(activity, 0).getText().toString()));
      assertBlocked(screen);
      assertEquals(1, lists.get());
      second.countDown();
      await(screen, activity -> done(activity).isEnabled());
      closeAndCheck(screen, 3);
      assertEquals(2, puts.get());
    }
  }

  @Test
  public void 담기_실패는_시트에서_보이고_다시_시도한_결과를_반영해요() throws Exception {
    failFirst = true;
    try (ActivityScenario<MainActivity> screen = open()) {
      add(screen, 0);
      assertBlocked(screen);
      first.countDown();
      await(
          screen,
          activity ->
              done(activity).isEnabled()
                  && sheet(activity)
                          .requireView()
                          .findViewById(R.id.add_reports_error)
                          .getVisibility()
                      == View.VISIBLE);
      screen.onActivity(
          activity -> {
            assertTrue(sheet(activity).isCancelable());
            assertTrue(
                ((BottomSheetDialog) sheet(activity).requireDialog()).getBehavior().isDraggable());
            assertEquals("담기", addButton(activity, 0).getText().toString());
          });
      capture("collection-add-error");
      assertEquals(List.of("r0"), saved);
      failFirst = false;
      add(screen, 0);
      await(screen, activity -> "담음".equals(addButton(activity, 0).getText().toString()));
      closeAndCheck(screen, 2);
      assertEquals(2, puts.get());
    }
  }

  private ActivityScenario<MainActivity> open() {
    ActivityScenario<MainActivity> screen = ActivityScenario.launch(MainActivity.class);
    screen.onActivity(
        activity ->
            activity
                .getSupportFragmentManager()
                .beginTransaction()
                .replace(
                    R.id.tab_content,
                    CollectionDetailFragment.create(new ReportCollection("테스트 모음", 1, "k1")),
                    "collection")
                .commitNow());
    await(screen, activity -> rows(activity) == 1);
    screen.onActivity(
        activity ->
            detail(activity)
                .requireView()
                .findViewById(R.id.detail_add_reports_button)
                .performClick());
    await(
        screen,
        activity ->
            sheet(activity) != null
                && sheet(activity).getView() != null
                && ((RecyclerView)
                            sheet(activity).requireView().findViewById(R.id.add_reports_list))
                        .getChildCount()
                    == 2);
    return screen;
  }

  private static void add(ActivityScenario<MainActivity> screen, int position) {
    await(
        screen,
        activity -> {
          RecyclerView list = sheet(activity).requireView().findViewById(R.id.add_reports_list);
          RecyclerView.ViewHolder row = list.findViewHolderForAdapterPosition(position);
          return row != null && row.getBindingAdapterPosition() == position;
        });
    screen.onActivity(activity -> addButton(activity, position).performClick());
  }

  private static void assertBlocked(ActivityScenario<MainActivity> screen) {
    screen.onActivity(
        activity -> {
          assertFalse(done(activity).isEnabled());
          assertFalse(sheet(activity).isCancelable());
        });
    onView(withId(R.id.add_reports_done)).inRoot(isDialog()).perform(click());
    screen.onActivity(
        activity ->
            sheet(activity)
                .requireDialog()
                .findViewById(com.google.android.material.R.id.touch_outside)
                .performClick());
    pressBack();
    onView(withId(com.google.android.material.R.id.design_bottom_sheet))
        .inRoot(isDialog())
        .perform(swipeDown());
    screen.onActivity(activity -> assertNotNull(sheet(activity)));
  }

  private void closeAndCheck(ActivityScenario<MainActivity> screen, int count) {
    onView(withId(R.id.add_reports_done)).inRoot(isDialog()).perform(click());
    await(
        screen,
        activity ->
            sheet(activity) == null
                && rows(activity) == count
                && ((RecyclerView)
                            detail(activity).requireView().findViewById(R.id.detail_reports_list))
                        .getChildCount()
                    == count
                && activity
                    .getString(R.string.collection_detail_summary, count)
                    .equals(
                        ((TextView) detail(activity).requireView().findViewById(R.id.detail_count))
                            .getText()
                            .toString()));
    assertEquals(2, lists.get());
    screen.onActivity(
        activity -> {
          RecyclerView list = detail(activity).requireView().findViewById(R.id.detail_reports_list);
          assertEquals(
              "리포트 n1",
              ((TextView)
                      list.findViewHolderForAdapterPosition(1)
                          .itemView
                          .findViewById(R.id.report_title))
                  .getText()
                  .toString());
        });
  }

  private static Fragment detail(MainActivity activity) {
    return activity.getSupportFragmentManager().findFragmentByTag("collection");
  }

  private static DialogFragment sheet(MainActivity activity) {
    return (DialogFragment)
        detail(activity).getChildFragmentManager().findFragmentByTag("add_reports_sheet");
  }

  private static View done(MainActivity activity) {
    return sheet(activity).requireView().findViewById(R.id.add_reports_done);
  }

  private static TextView addButton(MainActivity activity, int position) {
    RecyclerView list = sheet(activity).requireView().findViewById(R.id.add_reports_list);
    return list.findViewHolderForAdapterPosition(position)
        .itemView
        .findViewById(R.id.report_remove);
  }

  private static int rows(MainActivity activity) {
    RecyclerView list = detail(activity).requireView().findViewById(R.id.detail_reports_list);
    return list.getAdapter() == null ? -1 : list.getAdapter().getItemCount();
  }

  private static MockResponse page(List<String> ids) {
    StringBuilder body = new StringBuilder("{\"items\":[");
    for (String id : ids) {
      if (body.charAt(body.length() - 1) != '[') body.append(',');
      body.append("{\"id\":\"")
          .append(id)
          .append("\",\"title\":\"리포트 ")
          .append(id)
          .append(
              "\",\"channelName\":null,\"createdAt\":\"2026-12-01T00:00:00.000Z\",\"viewerContext\":{\"origin\":\"direct\"}}");
    }
    return json(body.append("],\"nextCursor\":null}").toString());
  }

  private static MockResponse json(String body) {
    return new MockResponse().setHeader("Content-Type", "application/json").setBody(body);
  }

  private static void await(
      ActivityScenario<MainActivity> screen, Predicate<MainActivity> condition) {
    long deadline = SystemClock.uptimeMillis() + 10_000;
    AtomicBoolean met = new AtomicBoolean();
    do {
      screen.onActivity(activity -> met.set(condition.test(activity)));
      if (met.get()) return;
      SystemClock.sleep(50);
    } while (SystemClock.uptimeMillis() < deadline);
    throw new AssertionError("모음 담기 화면이 바뀌지 않았어요.");
  }

  private static void capture(String name) throws Exception {
    InstrumentationRegistry.getInstrumentation().waitForIdleSync();
    Bitmap image = InstrumentationRegistry.getInstrumentation().getUiAutomation().takeScreenshot();
    File folder =
        new File(
            InstrumentationRegistry.getInstrumentation()
                .getTargetContext()
                .getExternalFilesDir(null),
            "report-check");
    assertTrue(folder.isDirectory() || folder.mkdirs());
    try (FileOutputStream output = new FileOutputStream(new File(folder, name + ".png"))) {
      assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, output));
    } finally {
      image.recycle();
    }
  }
}
