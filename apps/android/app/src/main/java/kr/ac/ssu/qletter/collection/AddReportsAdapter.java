package kr.ac.ssu.qletter.collection;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;
import kr.ac.ssu.qletter.R;
import kr.ac.ssu.qletter.common.VideoThumbnail;
import kr.ac.ssu.qletter.databinding.ItemCollectionReportBinding;

/** 리포트 추가 시트의 줄이에요. 모음 상세 줄과 같은 모양에 빼기 대신 담기를 둬요. */
final class AddReportsAdapter extends RecyclerView.Adapter<AddReportsAdapter.ViewHolder> {
  private final AddReportsViewModel model;

  AddReportsAdapter(AddReportsViewModel model) {
    this.model = model;
  }

  @NonNull
  @Override
  public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
    ItemCollectionReportBinding binding =
        ItemCollectionReportBinding.inflate(
            LayoutInflater.from(parent.getContext()), parent, false);
    // 줄 전체를 누르면 상세가 열리는 모음 상세와 달리, 여기서는 담기 버튼만 눌러요.
    binding.getRoot().setForeground(null);
    return new ViewHolder(binding);
  }

  @Override
  public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
    CollectionReport item = model.reports().get(position);
    Context context = holder.itemView.getContext();
    VideoThumbnail.load(holder.binding.reportThumbnail, item.getVideoId());
    holder.binding.reportTitle.setText(item.getTitle());
    holder.binding.reportChannel.setText(
        context.getString(
            R.string.report_meta,
            item.getChannelName(),
            CollectionReportAdapter.dayLabel(context, item.getCreatedAtMillis())));
    holder.binding.reportOrigin.setText(
        item.isChannelOrigin() ? R.string.report_origin_channel : R.string.report_origin_direct);
    holder.binding.reportDeliveryFailed.setVisibility(View.GONE);

    boolean added = model.isAdded(item.getId());
    boolean adding = model.isAdding(item.getId());
    holder.binding.reportRemove.setText(
        added
            ? R.string.add_reports_added
            : adding ? R.string.add_reports_adding : R.string.add_reports_add);
    holder.binding.reportRemove.setTextColor(
        context.getColor(added ? R.color.q_ink_subtle : R.color.q_ink_strong));
    holder.binding.reportRemove.setEnabled(!added && !adding);
    holder.binding.reportRemove.setContentDescription(
        added
            ? context.getString(R.string.add_reports_added)
            : context.getString(R.string.add_reports_add_description, item.getTitle()));
    holder.binding.reportRemove.setOnClickListener(
        v -> {
          int current = holder.getBindingAdapterPosition();
          if (current != RecyclerView.NO_POSITION) model.add(model.reports().get(current));
        });
    holder.itemView.setOnClickListener(null);
    holder.itemView.setClickable(false);
  }

  @Override
  public int getItemCount() {
    return model.reports().size();
  }

  static final class ViewHolder extends RecyclerView.ViewHolder {
    final ItemCollectionReportBinding binding;

    ViewHolder(ItemCollectionReportBinding binding) {
      super(binding.getRoot());
      this.binding = binding;
    }
  }
}
