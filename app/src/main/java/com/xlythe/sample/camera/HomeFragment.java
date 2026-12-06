package com.xlythe.sample.camera;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.IdRes;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.navigation.fragment.NavHostFragment;

/** The sample's home: a row for each use case, which opens its screen. */
public class HomeFragment extends Fragment {
    /** Each row's id, and the screen it opens, in pairs. */
    private static final int[][] ROWS = {
            {R.id.home_camera, R.id.main_fragment},
            {R.id.home_call, R.id.call_fragment},
            {R.id.home_chat, R.id.chat_fragment},
            {R.id.home_scan, R.id.qr_code_fragment},
            {R.id.home_ar, R.id.ar_fragment},
            {R.id.home_wear, R.id.wear_fragment},
    };

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
            @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_home, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        for (int[] row : ROWS) {
            @IdRes int destination = row[1];
            view.findViewById(row[0]).setOnClickListener(v ->
                    NavHostFragment.findNavController(this).navigate(destination));
        }
    }
}
