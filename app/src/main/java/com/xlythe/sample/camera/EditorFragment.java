package com.xlythe.sample.camera;

import static com.xlythe.sample.camera.MainActivity.TAG;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.PointF;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.PopupMenu;
import android.widget.Toast;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;
import androidx.core.os.BundleCompat;
import androidx.core.view.MenuProvider;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.Lifecycle;
import androidx.navigation.NavOptions;
import androidx.navigation.fragment.NavHostFragment;

import com.google.android.material.slider.Slider;
import com.google.android.material.tabs.TabLayout;
import com.xlythe.view.camera.edit.BrushPanelView;
import com.xlythe.view.camera.edit.CropView;
import com.xlythe.view.camera.edit.DrawingView;
import com.xlythe.view.camera.edit.EditHistory;
import com.xlythe.view.camera.edit.FilterStripView;
import com.xlythe.view.camera.edit.ObjectSelector;
import com.xlythe.view.camera.edit.Overlay;
import com.xlythe.view.camera.edit.OverlayView;
import com.xlythe.view.camera.edit.PictureEditor;
import com.xlythe.view.camera.edit.PictureEdits;
import com.xlythe.view.camera.edit.Selection;
import com.xlythe.view.camera.edit.SelectionView;
import com.xlythe.view.camera.gl.ColorMatrix;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * EditorFragment edits a picture the viewer opened, with the library's pieces laid out as an app
 * would: CropView to crop, turn and square up, FilterStripView for filters, DrawingView and
 * BrushPanelView to draw, OverlayView for stickers and text, SelectionView and ObjectSelector to
 * pick an object out and lift it onto a sticker, and one EditHistory to undo across them.
 * PictureEditor writes the result, which is filed in the gallery and opened in the viewer.
 *
 * <p>The drawing and the stickers lie over the whole picture, as PictureEdits lays an overlay,
 * so cropping crops them with it.</p>
 */
public class EditorFragment extends Fragment {
    /** The argument naming the picture to edit. */
    private static final String ARG_URI = "uri";

    /** The longest side of the picture shown while editing. */
    private static final int MAX_PREVIEW_SIDE = 1600;

    /** The longest side the drawing and stickers are drawn at to save. */
    private static final int MAX_OVERLAY_SIDE = 2048;

    /** How opaque an app bar icon is while there is nothing for it to do. */
    private static final int DISABLED_ICON_ALPHA = 97;

    /** The tools, in the order of their tabs. */
    private static final int TOOL_CROP = 0;
    private static final int TOOL_FILTER = 1;
    private static final int TOOL_DRAW = 2;
    private static final int TOOL_STICKERS = 3;
    private static final int TOOL_SELECT = 4;

    /** Decodes and files pictures off the main thread. */
    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor();
    /** Brings results back to the main thread. */
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    /** One undo across every tool. */
    private final EditHistory mHistory = new EditHistory();

    /** The picture being edited. */
    @Nullable private Uri mUri;
    /** The picture, upright, at about the screen's size, or null while it loads. */
    @Nullable private Bitmap mPreview;
    /** The picture, with the drawing and stickers over it. */
    @Nullable private View mCanvas;
    /** The picture, shown through the filter. */
    @Nullable private ImageView mPicture;
    /** The crop tool, which shows the picture itself. */
    @Nullable private CropView mCrop;
    /** The filter tool. */
    @Nullable private FilterStripView mFilters;
    /** The drawing over the picture. */
    @Nullable private DrawingView mDrawing;
    /** The drawing tool's brushes. */
    @Nullable private BrushPanelView mBrushes;
    /** The stickers and text over the drawing. */
    @Nullable private OverlayView mOverlays;
    /** Hears a tap or a loop with the select tool, and shows what was picked. */
    @Nullable private SelectionView mSelectionView;
    /** Lifts what was picked onto a sticker; enabled while something is. */
    @Nullable private View mLift;
    /** Picks objects out of the picture, made on the first selection; used off the main thread. */
    @Nullable private ObjectSelector mSelector;
    /** What is picked, or null. */
    @Nullable private Selection mSelection;
    /** Spins while the picture loads or saves. */
    @Nullable private View mProgress;
    /** Each tool's controls, in the order of the tools. */
    @Nullable private View[] mPanels;
    /** Whether a save is under way. */
    private boolean mSaving;

    /** The arguments that open this on a picture. */
    @NonNull
    static Bundle arguments(@NonNull Uri uri) {
        Bundle arguments = new Bundle();
        arguments.putParcelable(ARG_URI, uri);
        return arguments;
    }

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
            @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_editor, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        mCanvas = view.findViewById(R.id.editor_canvas);
        mPicture = view.findViewById(R.id.editor_picture);
        mCrop = view.findViewById(R.id.editor_crop);
        mFilters = view.findViewById(R.id.editor_filters);
        mDrawing = view.findViewById(R.id.editor_drawing);
        mBrushes = view.findViewById(R.id.editor_brushes);
        mOverlays = view.findViewById(R.id.editor_overlays);
        mProgress = view.findViewById(R.id.editor_progress);
        mSelectionView = view.findViewById(R.id.editor_selection);
        mLift = view.findViewById(R.id.editor_lift);
        mPanels = new View[] {view.findViewById(R.id.editor_crop_tools), mFilters, mBrushes,
                view.findViewById(R.id.editor_sticker_tools),
                view.findViewById(R.id.editor_select_tools)};

        mHistory.attach(mCrop);
        mHistory.attach(mFilters);
        mHistory.attach(mDrawing);
        mHistory.attach(mOverlays);
        mHistory.setOnHistoryChangedListener(() -> requireActivity().invalidateMenu());
        mBrushes.setDrawingView(mDrawing);
        mFilters.setOnFilterSelectedListener((index, intensity, matrix) ->
                mPicture.setColorFilter(ColorMatrix.toColorFilter(matrix)));
        setUpCropTools(view);
        setUpStickers(view);
        setUpSelection(view);
        setUpTabs(view.findViewById(R.id.editor_tools));
        requireActivity().addMenuProvider(new EditorMenu(), getViewLifecycleOwner(),
                Lifecycle.State.RESUMED);

        mUri = getArguments() == null ? null
                : BundleCompat.getParcelable(getArguments(), ARG_URI, Uri.class);
        if (mUri != null) {
            load(mUri);
        }
    }

    @Override
    public void onDestroyView() {
        mCanvas = null;
        mPicture = null;
        mCrop = null;
        mFilters = null;
        mDrawing = null;
        mBrushes = null;
        mOverlays = null;
        mSelectionView = null;
        mLift = null;
        mProgress = null;
        mPanels = null;
        super.onDestroyView();
    }

    @Override
    public void onDestroy() {
        ObjectSelector selector = mSelector;
        mSelector = null;
        mExecutor.shutdownNow();
        if (selector != null) {
            selector.close();
        }
        super.onDestroy();
    }

    // ---------- Loading ----------

    /** Decodes the picture upright and small, then shows it to every tool. */
    @MainThread
    private void load(@NonNull Uri uri) {
        Context context = requireContext().getApplicationContext();
        File file = new File(context.getCacheDir(), "editor-preview.png");
        PictureEditor editor = new PictureEditor(context, uri, file,
                new PictureEdits.Builder().build());
        editor.setOutputFormat(PictureEditor.FORMAT_PNG);
        editor.setMaxOutputPixels((long) MAX_PREVIEW_SIDE * MAX_PREVIEW_SIDE);
        editor.setOnPictureEditedListener(new PictureEditor.OnPictureEditedListener() {
            @Override
            public void onPictureEdited(@NonNull File preview) {
                mExecutor.execute(() -> {
                    Bitmap bitmap = BitmapFactory.decodeFile(preview.getPath());
                    mHandler.post(() -> show(bitmap));
                });
            }

            @Override
            public void onFailure() {
                show(null);
            }
        });
        editor.start();
    }

    @MainThread
    private void show(@Nullable Bitmap preview) {
        if (mPicture == null) {
            return;
        }
        mProgress.setVisibility(View.GONE);
        if (preview == null) {
            Log.w(TAG, "Could not open " + mUri + " to edit");
            Toast.makeText(requireContext(), R.string.editor_failed, Toast.LENGTH_LONG).show();
            NavHostFragment.findNavController(this).popBackStack();
            return;
        }
        mPreview = preview;
        mPicture.setImageBitmap(preview);
        mCrop.setPicture(preview);
        mFilters.setPicture(preview);
        // The drawing and stickers are kept in the picture's own pixels, here the preview's.
        mDrawing.setDrawingSize(preview.getWidth(), preview.getHeight());
        mOverlays.setCanvasSize(preview.getWidth(), preview.getHeight());
        mSelectionView.setCanvasSize(preview.getWidth(), preview.getHeight());
        requireActivity().invalidateMenu();
    }

    // ---------- Tools ----------

    private void setUpTabs(@NonNull TabLayout tabs) {
        int[] icons = {R.drawable.ic_crop_rotate, R.drawable.ic_tune, R.drawable.ic_brush,
                R.drawable.ic_emoji, R.drawable.ic_highlight_alt};
        int[] labels = {R.string.editor_tool_crop, R.string.editor_tool_filter,
                R.string.editor_tool_draw, R.string.editor_tool_stickers,
                R.string.editor_tool_select};
        // Selecting needs a segmenter, which the core build's sample goes without.
        int count = ObjectSelector.isAvailable() ? icons.length : TOOL_SELECT;
        for (int i = 0; i < count; i++) {
            tabs.addTab(tabs.newTab().setIcon(icons[i]).setText(labels[i]), i == TOOL_DRAW);
        }
        tabs.addOnTabSelectedListener(new TabLayout.OnTabSelectedListener() {
            @Override
            public void onTabSelected(TabLayout.Tab tab) {
                choose(tab.getPosition());
            }

            @Override
            public void onTabUnselected(TabLayout.Tab tab) {}

            @Override
            public void onTabReselected(TabLayout.Tab tab) {}
        });
        choose(TOOL_DRAW);
    }

    /** Shows a tool's controls, and the picture as that tool works on it. */
    @MainThread
    private void choose(int tool) {
        for (int i = 0; i < mPanels.length; i++) {
            mPanels[i].setVisibility(i == tool ? View.VISIBLE : View.GONE);
        }
        boolean cropping = tool == TOOL_CROP;
        if (cropping && mPreview != null) {
            // The frame crops what will be saved: the view draws the filter and the drawing and
            // stickers over the picture, keeping its steps to undo, and finds a page beneath them.
            mCrop.setEdits(edits(mPreview.getWidth(), mPreview.getHeight()));
        }
        mCrop.setVisibility(cropping ? View.VISIBLE : View.GONE);
        mCanvas.setVisibility(cropping ? View.GONE : View.VISIBLE);
        // A finger draws only with the drawing tool; with the stickers it moves them alone.
        mDrawing.setEnabled(tool == TOOL_DRAW);
        mOverlays.setEnabled(tool == TOOL_DRAW || tool == TOOL_STICKERS);
        mSelectionView.setVisibility(tool == TOOL_SELECT ? View.VISIBLE : View.GONE);
        if (tool != TOOL_SELECT) {
            showSelection(null);
        }
    }

    private void setUpCropTools(@NonNull View root) {
        root.findViewById(R.id.editor_rotate).setOnClickListener(v -> mCrop.rotate90(true));
        root.findViewById(R.id.editor_flip).setOnClickListener(v -> mCrop.flipHorizontal());
        root.findViewById(R.id.editor_aspect).setOnClickListener(this::chooseProportions);
        root.findViewById(R.id.editor_document).setOnClickListener(v -> {
            if (!mCrop.fitDocument()) {
                Toast.makeText(requireContext(), R.string.editor_no_document,
                        Toast.LENGTH_SHORT).show();
            }
        });
        root.findViewById(R.id.editor_perspective).setOnClickListener(v -> {
            mCrop.setPerspectiveMode(!mCrop.isPerspectiveMode());
            v.setActivated(mCrop.isPerspectiveMode());
        });
        Slider straighten = root.findViewById(R.id.editor_straighten);
        straighten.addOnChangeListener((slider, value, fromUser) -> {
            if (fromUser) {
                mCrop.setStraightenDegrees(value);
            }
        });
        mCrop.setOnEditsChangedListener(edits -> {
            if (straighten.getValue() != edits.getStraightenDegrees()) {
                straighten.setValue(edits.getStraightenDegrees());
            }
        });
    }

    /** Offers the proportions the crop can be held to. */
    private void chooseProportions(@NonNull View anchor) {
        PopupMenu menu = new PopupMenu(requireContext(), anchor);
        int[] labels = {R.string.editor_aspect_free, R.string.editor_aspect_original,
                R.string.editor_aspect_square, R.string.editor_aspect_4_3,
                R.string.editor_aspect_16_9, R.string.editor_aspect_card,
                R.string.editor_aspect_a4};
        for (int i = 0; i < labels.length; i++) {
            menu.getMenu().add(Menu.NONE, i, i, labels[i]);
        }
        menu.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 0: mCrop.setFreeAspectRatio(); break;
                case 1: mCrop.setOriginalAspectRatio(); break;
                case 2: mCrop.setAspectRatio(1, 1); break;
                case 3: mCrop.setAspectRatio(4, 3); break;
                case 4: mCrop.setAspectRatio(16, 9); break;
                case 5: mCrop.setAspectRatio(856, 540); break;
                default: mCrop.setAspectRatio(210, 297); break;
            }
            return true;
        });
        menu.show();
    }

    private void setUpStickers(@NonNull View root) {
        StickerTools.setUpSticker(root.findViewById(R.id.editor_sticker_heart),
                R.raw.sticker_heart, "image/png", mOverlays);
        StickerTools.setUpSticker(root.findViewById(R.id.editor_sticker_star),
                R.raw.sticker_star, "image/gif", mOverlays);
        root.findViewById(R.id.editor_text).setOnClickListener(
                v -> StickerTools.editText(requireContext(), mOverlays));
        View deleteZone = root.findViewById(R.id.editor_delete_zone);
        mOverlays.setDropTargetEnabled(true);
        mOverlays.setDeleteZone(deleteZone);
        mOverlays.setOnOverlayChangedListener(new OverlayView.OnOverlayChangedListener() {
            @Override
            public void onOverlaysChanged(@NonNull List<Overlay> items) {}

            @Override
            public void onSelectionChanged(@Nullable Overlay overlay) {
                deleteZone.setVisibility(overlay != null ? View.VISIBLE : View.GONE);
            }
        });
    }

    private void setUpSelection(@NonNull View root) {
        mSelectionView.setOnSelectListener(new SelectionView.OnSelectListener() {
            @Override
            public void onTap(float x, float y) {
                select(selector -> selector.selectAt(x, y));
            }

            @Override
            public void onLoop(@NonNull float[] loop) {
                select(selector -> selector.selectWithin(loop));
            }
        });
        root.findViewById(R.id.editor_subjects).setOnClickListener(
                v -> select(ObjectSelector::selectSubjects));
        mLift.setOnClickListener(v -> lift());
    }

    /** How a selection is asked of the selector. */
    private interface Pick {
        @WorkerThread
        @Nullable
        Selection from(@NonNull ObjectSelector selector);
    }

    /** Picks something out off the main thread, and shows it. */
    @MainThread
    private void select(@NonNull Pick pick) {
        Bitmap preview = mPreview;
        if (preview == null) {
            return;
        }
        Context context = requireContext().getApplicationContext();
        mExecutor.execute(() -> {
            if (mSelector == null) {
                // Any object where the app has MediaPipe's interactive segmenter and its model,
                // every subject where it has ML Kit's subject segmentation, and people otherwise.
                mSelector = new ObjectSelector(context, preview);
            }
            Selection selection = pick.from(mSelector);
            mHandler.post(() -> {
                showSelection(selection);
                if (selection == null && isAdded()) {
                    Toast.makeText(requireContext(), R.string.editor_nothing_selected,
                            Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    @MainThread
    private void showSelection(@Nullable Selection selection) {
        mSelection = selection;
        if (mSelectionView != null) {
            mSelectionView.setSelection(selection);
            mLift.setEnabled(selection != null);
        }
    }

    /**
     * Lifts what was picked onto a sticker where it lies, and moves to the stickers to place it.
     * What it leaves behind stays in the picture: filling that is a job for the app's own tools.
     */
    @MainThread
    private void lift() {
        Selection selection = mSelection;
        if (selection == null || mOverlays == null) {
            return;
        }
        Bitmap cutout = selection.getCutout();
        Rect bounds = selection.getBounds();
        Context context = requireContext().getApplicationContext();
        mExecutor.execute(() -> {
            File file = new File(context.getCacheDir(),
                    "lifted-" + System.currentTimeMillis() + ".png");
            try (OutputStream out = new FileOutputStream(file)) {
                cutout.compress(Bitmap.CompressFormat.PNG, 100, out);
            } catch (IOException e) {
                Log.w(TAG, "Could not keep the cutout", e);
                return;
            }
            mHandler.post(() -> {
                if (mOverlays == null) {
                    return;
                }
                Overlay sticker = mOverlays.addImage(Uri.fromFile(file), "image/png",
                        new PointF(bounds.exactCenterX(), bounds.exactCenterY()));
                if (sticker != null) {
                    mOverlays.updateOverlay(new Overlay.Builder(sticker)
                            .setSize(bounds.width(), bounds.height()).build());
                    mOverlays.select(sticker.getId());
                }
                TabLayout tabs = requireView().findViewById(R.id.editor_tools);
                tabs.selectTab(tabs.getTabAt(TOOL_STICKERS));
            });
        });
    }

    /**
     * The edits as they stand: the crop's geometry, the filter, and the drawing with the stickers
     * over it, drawn at a size.
     */
    @NonNull
    private PictureEdits edits(int overlayWidth, int overlayHeight) {
        return new PictureEdits.Builder(mCrop.getEdits())
                .setColorMatrix(mFilters.getColorMatrix())
                .setOverlay(mOverlays.toBitmap(overlayWidth, overlayHeight, 0,
                        mDrawing.getDrawing()))
                .build();
    }

    // ---------- Saving ----------

    /** Writes the edited picture, files it in the gallery, and opens it in the viewer. */
    @MainThread
    private void save() {
        if (mUri == null || mPreview == null || mSaving) {
            return;
        }
        mSaving = true;
        mProgress.setVisibility(View.VISIBLE);
        requireActivity().invalidateMenu();
        float scale = MAX_OVERLAY_SIDE / (float) Math.max(mPreview.getWidth(),
                mPreview.getHeight());
        PictureEdits edits = edits(Math.round(mPreview.getWidth() * scale),
                Math.round(mPreview.getHeight() * scale));
        Context context = requireContext().getApplicationContext();
        File output = new File(context.getCacheDir(), "edited-" + System.currentTimeMillis()
                + ".jpg");
        PictureEditor editor = new PictureEditor(context, mUri, output, edits);
        editor.setOutputFormat(PictureEditor.FORMAT_JPEG);
        editor.setOnPictureEditedListener(new PictureEditor.OnPictureEditedListener() {
            @Override
            public void onPictureEdited(@NonNull File file) {
                mExecutor.execute(() -> {
                    Uri saved = fileInGallery(context, file);
                    mHandler.post(() -> saved(saved));
                });
            }

            @Override
            public void onFailure() {
                saved(null);
            }
        });
        editor.start();
    }

    @MainThread
    private void saved(@Nullable Uri uri) {
        mSaving = false;
        if (!isAdded() || mProgress == null) {
            return;
        }
        mProgress.setVisibility(View.GONE);
        requireActivity().invalidateMenu();
        if (uri == null) {
            Toast.makeText(requireContext(), R.string.editor_failed, Toast.LENGTH_LONG).show();
            return;
        }
        Toast.makeText(requireContext(), R.string.editor_saved, Toast.LENGTH_SHORT).show();
        // The copy shows in place of the editor, so Back returns to the picture it came from.
        NavHostFragment.findNavController(this).navigate(R.id.viewer_fragment,
                ViewerFragment.arguments(uri),
                new NavOptions.Builder().setPopUpTo(R.id.editor_fragment, true).build());
    }

    /** Copies a picture into the gallery's Pictures, returning where it went, or null. */
    @WorkerThread
    @Nullable
    private static Uri fileInGallery(@NonNull Context context, @NonNull File file) {
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, file.getName());
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        if (Build.VERSION.SDK_INT >= 29) {
            values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES);
        } else {
            File pictures = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_PICTURES);
            values.put(MediaStore.Images.Media.DATA,
                    new File(pictures, file.getName()).getAbsolutePath());
        }
        ContentResolver resolver = context.getContentResolver();
        Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) {
            return null;
        }
        try (InputStream in = new FileInputStream(file);
                OutputStream out = resolver.openOutputStream(uri)) {
            if (out == null) {
                throw new IOException("No stream for " + uri);
            }
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = in.read(buffer)) != -1) {
                out.write(buffer, 0, count);
            }
            return uri;
        } catch (IOException e) {
            Log.w(TAG, "Could not file " + file + " in the gallery", e);
            resolver.delete(uri, null, null);
            return null;
        } finally {
            if (!file.delete()) {
                Log.w(TAG, "Could not delete " + file);
            }
        }
    }

    /** Undo, Redo and Save, in the app bar. */
    private final class EditorMenu implements MenuProvider {
        @Override
        public void onCreateMenu(@NonNull Menu menu, @NonNull MenuInflater inflater) {
            inflater.inflate(R.menu.editor, menu);
        }

        @Override
        public void onPrepareMenu(@NonNull Menu menu) {
            setEnabled(menu.findItem(R.id.editor_undo), mHistory.canUndo());
            setEnabled(menu.findItem(R.id.editor_redo), mHistory.canRedo());
            setEnabled(menu.findItem(R.id.editor_save), mPreview != null && !mSaving);
        }

        /** Enables an item, and dims its icon while it is not. */
        private void setEnabled(@NonNull MenuItem item, boolean enabled) {
            item.setEnabled(enabled);
            if (item.getIcon() != null) {
                item.getIcon().mutate().setAlpha(enabled ? 255 : DISABLED_ICON_ALPHA);
            }
        }

        @Override
        public boolean onMenuItemSelected(@NonNull MenuItem item) {
            if (item.getItemId() == R.id.editor_undo) {
                mHistory.undo();
            } else if (item.getItemId() == R.id.editor_redo) {
                mHistory.redo();
            } else if (item.getItemId() == R.id.editor_save) {
                save();
            } else {
                return false;
            }
            return true;
        }
    }
}
