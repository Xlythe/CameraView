package com.xlythe.view.camera.text;

import androidx.annotation.NonNull;

/** Reaches what {@link RecognizedText} keeps to its package, for tests in other packages. */
public final class RecognizedTextAccess {
    private RecognizedTextAccess() {}

    /** The line's text from one word to another, as the line itself works it out. */
    @NonNull
    public static String textBetween(@NonNull RecognizedText.Line line, int first, int last) {
        return line.textBetween(first, last);
    }
}
