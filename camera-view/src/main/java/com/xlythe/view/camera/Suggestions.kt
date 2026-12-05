package com.xlythe.view.camera

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn

/**
 * What the camera notices while a shot is framed, as [CameraView.setDetections] asks: everything
 * in view now, then each change, as a [CameraView.SuggestionListener] hears it. A collector that
 * falls behind gets the latest list.
 *
 * Collecting doesn't turn detections on; [CameraView.setDetections] does.
 */
fun CameraView.suggestionFlow(): Flow<List<Suggestion>> = callbackFlow {
    val listener = CameraView.SuggestionListener { suggestions -> trySend(suggestions) }
    addSuggestionListener(listener)
    trySend(getSuggestions())
    awaitClose { removeSuggestionListener(listener) }
}.flowOn(Dispatchers.Main).conflate()
