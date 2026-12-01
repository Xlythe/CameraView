package com.xlythe.view.camera.caption;

import androidx.annotation.NonNull;

/** A subtitle file format that {@link Captions} writes. */
public enum CaptionFormat {
    /** SubRip, the {@code .srt} file nearly every player reads. */
    SUB_RIP("srt", "application/x-subrip"),

    /** WebVTT, the {@code .vtt} file a browser's {@code <track>} reads. */
    WEB_VTT("vtt", "text/vtt");

    /** The file extension, without the dot. */
    @NonNull private final String mExtension;
    /** The MIME type, for a share intent or a MediaStore entry. */
    @NonNull private final String mMimeType;

    CaptionFormat(@NonNull String extension, @NonNull String mimeType) {
        mExtension = extension;
        mMimeType = mimeType;
    }

    /** The file extension, without the dot: {@code srt} or {@code vtt}. */
    @NonNull
    public String getExtension() {
        return mExtension;
    }

    /** The MIME type: {@code application/x-subrip} or {@code text/vtt}. */
    @NonNull
    public String getMimeType() {
        return mMimeType;
    }
}
