package kr.ac.ssu.qletter.collection;

import android.app.Dialog;
import android.content.DialogInterface;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.view.ViewCompat;
import androidx.fragment.app.FragmentManager;
import androidx.lifecycle.ViewModelProvider;
import androidx.recyclerview.widget.LinearLayoutManager;
import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.bottomsheet.BottomSheetDialogFragment;
import java.util.ArrayList;
import kr.ac.ssu.qletter.R;
import kr.ac.ssu.qletter.common.QletterApplication;
import kr.ac.ssu.qletter.databinding.BottomSheetAddReportsBinding;

/**
 * 모음 상세에서 내 리포트를 골라 이 모음에 담는 시트예요(ADR-0056).
 *
 * <p>담기는 줄마다 바로 보내요. 하나라도 담았으면 시트가 닫힐 때 REQUEST_KEY로 알려서 모음 상세가 목록·개수를 다시 받아요.
 */
public final class AddReportsSheet extends BottomSheetDialogFragment {
  public static final String REQUEST_KEY = "add_reports_sheet";

  private static final String ARG_COLLECTION_ID = "collectionId";
  private static final String ARG_ADDED = "added";
  private static final String TAG = "add_reports_sheet";

  private BottomSheetAddReportsBinding sheet;
  private AddReportsViewModel model;
  private AddReportsAdapter adapter;

  /** alreadyAdded는 모음 상세가 이미 받아 둔 리포트 ID예요. 시트에서 담음으로 보여요. */
  public static void open(
      FragmentManager manager, String collectionId, ArrayList<String> alreadyAdded) {
    if (manager.findFragmentByTag(TAG) != null || manager.isStateSaved()) return;
    AddReportsSheet fragment = new AddReportsSheet();
    Bundle args = new Bundle();
    args.putString(ARG_COLLECTION_ID, collectionId);
    args.putStringArrayList(ARG_ADDED, alreadyAdded);
    fragment.setArguments(args);
    fragment.show(manager, TAG);
  }

  @Override
  public int getTheme() {
    return R.style.ThemeOverlay_Qletter_BottomSheet;
  }

  @NonNull
  @Override
  public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
    BottomSheetDialog dialog = (BottomSheetDialog) super.onCreateDialog(savedInstanceState);
    dialog.getBehavior().setSkipCollapsed(true);
    dialog.getBehavior().setState(BottomSheetBehavior.STATE_EXPANDED);
    return dialog;
  }

  @Nullable
  @Override
  public View onCreateView(
      @NonNull LayoutInflater inflater,
      @Nullable ViewGroup container,
      @Nullable Bundle savedInstanceState) {
    sheet = BottomSheetAddReportsBinding.inflate(inflater, container, false);
    return sheet.getRoot();
  }

  @Override
  public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
    super.onViewCreated(view, savedInstanceState);
    QletterApplication app = (QletterApplication) requireActivity().getApplication();
    model = new ViewModelProvider(this).get(AddReportsViewModel.class);
    ArrayList<String> alreadyAdded = requireArguments().getStringArrayList(ARG_ADDED);
    model.start(
        new CollectionApi(app.api(), getResources()),
        requireArguments().getString(ARG_COLLECTION_ID),
        alreadyAdded == null ? new ArrayList<>() : alreadyAdded);

    adapter = new AddReportsAdapter(model);
    sheet.addReportsList.setLayoutManager(new LinearLayoutManager(requireContext()));
    sheet.addReportsList.setAdapter(adapter);
    // 처음 목록을 못 받았으면 같은 버튼이 다시 시도예요.
    sheet.addReportsMore.setOnClickListener(v -> model.load(!model.reports().isEmpty()));
    sheet.addReportsDone.setOnClickListener(
        v -> {
          if (!model.hasPendingAdds()) dismiss();
        });
    ViewCompat.setAccessibilityPaneTitle(view, getString(R.string.add_reports_title));

    model
        .changes()
        .observe(
            getViewLifecycleOwner(),
            seq -> {
              adapter.notifyDataSetChanged();
              renderDismissState();
            });
    model.status().observe(getViewLifecycleOwner(), this::render);
    renderDismissState();
  }

  /** 완료·뒤로·바깥 터치·아래로 끌기 모두 마지막 담기 응답을 기다려요(ADR-0058). */
  private void renderDismissState() {
    boolean pending = model.hasPendingAdds();
    sheet.addReportsDone.setEnabled(!pending);
    setCancelable(!pending);
    Dialog dialog = getDialog();
    if (dialog instanceof BottomSheetDialog)
      ((BottomSheetDialog) dialog).getBehavior().setDraggable(!pending);
  }

  @Override
  public void onDismiss(@NonNull DialogInterface dialog) {
    // 회전으로 다시 만들어질 때는 알리지 않고, 사용자가 닫을 때만 한 번 알려요.
    if (model != null
        && Boolean.TRUE.equals(model.changed().getValue())
        && !isStateSaved()
        && !getParentFragmentManager().isStateSaved())
      getParentFragmentManager().setFragmentResult(REQUEST_KEY, new Bundle());
    super.onDismiss(dialog);
  }

  @Override
  public void onDestroyView() {
    super.onDestroyView();
    sheet = null;
  }

  private void render(AddReportsViewModel.Status status) {
    boolean empty = model.reports().isEmpty();
    sheet.addReportsLoading.setVisibility(status.loading ? View.VISIBLE : View.GONE);
    if (status.loadError != null) showMessage(status.loadError);
    else if (!status.loading && empty) showMessage(getString(R.string.add_reports_empty));
    else sheet.addReportsMessage.setVisibility(View.GONE);
    sheet.addReportsMore.setVisibility(
        model.hasMore() || status.loadError != null ? View.VISIBLE : View.GONE);
    sheet.addReportsMore.setEnabled(!status.loading);
    sheet.addReportsError.setVisibility(status.addError == null ? View.GONE : View.VISIBLE);
    if (status.addError != null) sheet.addReportsError.setText(status.addError);
  }

  private void showMessage(String message) {
    sheet.addReportsMessage.setText(message);
    sheet.addReportsMessage.setVisibility(View.VISIBLE);
  }
}
