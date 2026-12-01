package kr.ac.ssu.qletter.common;

import android.widget.ImageView;
import androidx.annotation.Nullable;
import com.bumptech.glide.Glide;
import com.bumptech.glide.load.resource.bitmap.CenterCrop;
import com.bumptech.glide.load.resource.bitmap.RoundedCorners;

/**
 * 영상 ID로 YouTube 썸네일을 불러와요. 서버 API는 썸네일 주소를 주지 않아서 YouTube가 공개하는 고정 주소를 써요(ADR-0055).
 *
 * <p>목록 줄이 재사용될 때 이전 이미지가 남지 않게 ID가 없으면 비워요. 못 불러오면 레이아웃의 회색 바탕이 그대로 보여요.
 */
public final class VideoThumbnail {
  private VideoThumbnail() {}

  public static void load(ImageView view, @Nullable String videoId) {
    if (videoId == null || !videoId.matches("[A-Za-z0-9_-]{11}")) {
      Glide.with(view).clear(view);
      return;
    }
    int radius = Math.round(8 * view.getResources().getDisplayMetrics().density);
    // mqdefault는 16:9(320×180)라 위아래 검은 띠가 없어요.
    Glide.with(view)
        .load("https://i.ytimg.com/vi/" + videoId + "/mqdefault.jpg")
        .transform(new CenterCrop(), new RoundedCorners(radius))
        .into(view);
  }
}
