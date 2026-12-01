package kr.ac.ssu.qletter.collection;

import android.os.Handler;
import android.os.Looper;
import androidx.annotation.Nullable;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import okhttp3.Call;

/**
 * 리포트 추가 시트의 내 리포트 목록과 담기 요청을 시트보다 오래 들고 있어요.
 *
 * <p>회전해도 같은 목록·담김 표시·진행 중인 요청을 이어 받아요. 담기는 줄마다 바로 보내고, 이미 담긴 리포트도 서버가 성공으로 답해요.
 */
public final class AddReportsViewModel extends ViewModel {
  /** 목록·더 보기·오류 상태예요. */
  static final class Status {
    final boolean loading;
    @Nullable final String loadError;
    @Nullable final String addError;

    private Status(boolean loading, @Nullable String loadError, @Nullable String addError) {
      this.loading = loading;
      this.loadError = loadError;
      this.addError = addError;
    }
  }

  private final Handler main = new Handler(Looper.getMainLooper());
  private final List<CollectionReport> reports = new ArrayList<>();
  private final Set<String> added = new HashSet<>();
  private final Set<String> adding = new HashSet<>();
  private final MutableLiveData<Integer> changes = new MutableLiveData<>(0);
  private final MutableLiveData<Status> status =
      new MutableLiveData<>(new Status(false, null, null));
  private final MutableLiveData<Boolean> changed = new MutableLiveData<>(false);
  private CollectionApi api;
  private String collectionId;
  @Nullable private String cursor;
  private Call loadCall;
  private int seq;
  private boolean cleared;

  /** 처음 한 번만 목록을 불러와요. 이미 모음에 있는 리포트는 담음으로 시작해요. */
  void start(CollectionApi api, String collectionId, List<String> alreadyAdded) {
    if (this.api != null) return;
    this.api = api;
    this.collectionId = collectionId;
    added.addAll(alreadyAdded);
    load(false);
  }

  List<CollectionReport> reports() {
    return reports;
  }

  LiveData<Integer> changes() {
    return changes;
  }

  LiveData<Status> status() {
    return status;
  }

  /** 하나라도 담았으면 true예요. 시트가 닫힐 때 모음 상세에 알려요. */
  LiveData<Boolean> changed() {
    return changed;
  }

  boolean hasMore() {
    return cursor != null;
  }

  boolean isAdded(String reportId) {
    return added.contains(reportId);
  }

  boolean isAdding(String reportId) {
    return adding.contains(reportId);
  }

  /** 담기 응답을 기다리는 중이에요. 이때 시트를 닫으면 결과를 모음 상세에 알리지 못해서 닫기를 막아요. */
  boolean busy() {
    return !adding.isEmpty();
  }

  /** more가 false면 처음부터, true면 이어서 받아요. */
  void load(boolean more) {
    Status now = status.getValue();
    if (now.loading || (more && cursor == null)) return;
    status.setValue(new Status(true, null, now.addError));
    loadCall =
        api.myReports(
            more ? cursor : null,
            new CollectionApi.Result<CollectionApi.Page<CollectionReport>>() {
              @Override
              public void onSuccess(CollectionApi.Page<CollectionReport> page) {
                onMain(
                    () -> {
                      if (!more) reports.clear();
                      reports.addAll(page.items);
                      cursor = page.nextCursor;
                      publish();
                      status.setValue(new Status(false, null, status.getValue().addError));
                    });
              }

              @Override
              public void onError(String message) {
                onMain(
                    () -> status.setValue(new Status(false, message, status.getValue().addError)));
              }
            });
  }

  void add(CollectionReport report) {
    String id = report.getId();
    if (added.contains(id) || adding.contains(id)) return;
    adding.add(id);
    status.setValue(new Status(status.getValue().loading, status.getValue().loadError, null));
    publish();
    api.addReport(
        collectionId,
        id,
        new CollectionApi.Result<Void>() {
          @Override
          public void onSuccess(Void value) {
            onMain(
                () -> {
                  adding.remove(id);
                  added.add(id);
                  changed.setValue(true);
                  publish();
                  // 마지막 담기가 끝나면 시트가 다시 닫힐 수 있게 상태를 다시 그려요.
                  Status now = status.getValue();
                  status.setValue(new Status(now.loading, now.loadError, now.addError));
                });
          }

          @Override
          public void onError(String message) {
            onMain(
                () -> {
                  adding.remove(id);
                  Status now = status.getValue();
                  status.setValue(new Status(now.loading, now.loadError, message));
                  publish();
                });
          }
        });
  }

  @Override
  protected void onCleared() {
    // 담기는 서버에 반영되도록 두고, 결과를 받을 화면이 없으니 목록 요청만 취소해요.
    cleared = true;
    if (loadCall != null) loadCall.cancel();
    main.removeCallbacksAndMessages(null);
  }

  /** 작업 스레드에서 온 응답을 메인 스레드로 넘겨요. ViewModel이 정리된 뒤에는 버려요. */
  private void onMain(Runnable action) {
    main.post(
        () -> {
          if (!cleared) action.run();
        });
  }

  private void publish() {
    changes.setValue(++seq);
  }
}
