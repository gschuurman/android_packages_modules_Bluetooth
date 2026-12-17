/*
 * Copyright (C) 2016 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.bluetooth.a2dpsink;

import static java.util.Objects.requireNonNull;

import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.AudioManager.OnAudioFocusChangeListener;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Message;
import android.util.Log;

import com.android.bluetooth.R;
import com.android.bluetooth.Util;
import com.android.bluetooth.btservice.AdapterService;
import com.android.internal.annotations.VisibleForTesting;

/**
 * Bluetooth A2DP SINK Streaming Handler.
 *
 * <p>This handler defines how the stack behaves once the A2DP connection is established and both
 * devices are ready for streaming. For simplification we assume that the connection can either
 * stream music immediately (i.e. data packets coming in or have potential to come in) or it cannot
 * stream (i.e. Idle and Open states are treated alike). See Fig 4-1 of GAVDP Spec 1.0.
 *
 * <p>Note: There are several different audio tracks that a connected phone may like to transmit
 * over the A2DP stream including Music, Navigation, Assistant, and Notifications. Music is the only
 * track that is almost always accompanied with an AVRCP play/pause command.
 *
 * <p>Streaming is initiated by either an explicit play command from user interaction or audio
 * coming from the phone. Streaming is terminated when either the user pauses the audio, the audio
 * stream from the phone ends, the phone disconnects, or audio focus is lost. During playback if
 * there is a change to audio focus playback may be temporarily paused and then resumed when focus
 * is restored.
 */
public class A2dpSinkStreamHandler extends Handler {
    private static final String TAG = A2dpSinkStreamHandler.class.getSimpleName();

    // Configuration Variables
    private static final int DEFAULT_DUCK_PERCENT = 25;

    // Incoming events.
    public static final int SRC_STR_START = 0; // Audio stream from remote device started
    public static final int SRC_STR_STOP = 1; // Audio stream from remote device stopped
    public static final int SNK_PLAY = 2; // Play command was generated from local device
    public static final int SNK_PAUSE = 3; // Pause command was generated from local device
    public static final int SRC_PLAY = 4; // Play command was generated from remote device
    public static final int SRC_PAUSE = 5; // Pause command was generated from remote device
    public static final int DISCONNECT = 6; // Remote device was disconnected
    public static final int AUDIO_FOCUS_CHANGE = 7; // Audio focus callback with associated change
    public static final int REQUEST_FOCUS = 8; // Request focus when the media service is active
    // Give back the transient focus taken for a stream the remote started without playing media
    @VisibleForTesting static final int RELEASE_TRANSIENT_FOCUS = 9;
    // Streams stop and restart around each sound of an alert; don't hand focus back in between
    private static final long RELEASE_TRANSIENT_FOCUS_DELAY_MS = 1500;

    // Playback the remote reports takes full focus (and becomes the media source) only once it
    // has kept playing this long: a phone reports its navigation prompts as playing too, and
    // those must not stop the local source for good. Until then it plays with transient focus.
    @VisibleForTesting static final int UPGRADE_TRANSIENT_FOCUS = 10;

    @VisibleForTesting static final long UPGRADE_TRANSIENT_FOCUS_DELAY_MS = 5000;

    // Used to indicate focus lost
    private static final int STATE_FOCUS_LOST = 0;
    // Used to inform bluedroid that focus is granted
    private static final int STATE_FOCUS_GRANTED = 1;

    // Private variables.
    private final AdapterService mAdapterService;
    private final A2dpSinkNativeInterface mNativeInterface;
    private final AudioManager mAudioManager;

    // Keep track if the remote device is providing audio
    private boolean mStreamAvailable = false;
    // Keep track of the relevant audio focus (None, Transient, Gain)
    private int mAudioFocus = AudioManager.AUDIOFOCUS_NONE;

    // In order for Bluetooth to be considered as an audio source capable of receiving media key
    // events (In the eyes of MediaSessionService), we need an active MediaPlayer in addition to a
    // MediaSession. Because of this, the media player below plays an incredibly short, silent audio
    // sample so that MediaSessionService and AudioPlaybackStateMonitor will believe that we're the
    // current active player and send the Bluetooth process media events. This allows AVRCP
    // controller to create a MediaSession and handle the events if it would like. The player and
    // session requirement is a restriction currently imposed by the media framework code and could
    // be reconsidered in the future.
    private MediaPlayer mMediaPlayer = null;

    // Focus changes when we are currently holding focus.
    private final OnAudioFocusChangeListener mAudioFocusListener =
            focusChange -> {
                Log.d(TAG, "onAudioFocusChangeListener(focusChange= " + focusChange + ")");
                A2dpSinkStreamHandler.this
                        .obtainMessage(AUDIO_FOCUS_CHANGE, focusChange)
                        .sendToTarget();
            };

    A2dpSinkStreamHandler(AdapterService adapterService, A2dpSinkNativeInterface nativeInterface) {
        mAdapterService = requireNonNull(adapterService);
        mNativeInterface = requireNonNull(nativeInterface);
        mAudioManager = requireNonNull(mAdapterService.getSystemService(AudioManager.class));
    }

    /** Safely clean up this stream handler object */
    public void cleanup() {
        abandonAudioFocus();
        removeCallbacksAndMessages(null);
    }

    void requestAudioFocus(boolean request) {
        obtainMessage(REQUEST_FOCUS, request).sendToTarget();
    }

    /** The remote reports whether it is playing media (AVRCP play status). */
    void onRemotePlayStatusChanged(boolean playing) {
        sendEmptyMessage(playing ? SRC_PLAY : SRC_PAUSE);
    }

    int getFocusState() {
        return mAudioFocus;
    }

    boolean isPlaying() {
        return (mStreamAvailable
                && (mAudioFocus == AudioManager.AUDIOFOCUS_GAIN
                        || mAudioFocus == AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                        || mAudioFocus == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK));
    }

    public void onAudioStateChanged(int state) {
        Log.d(
                TAG,
                "onAudioStateChanged("
                        + ("state=" + A2dpSinkNativeInterface.audioStateToString(state))
                        + ")");
        if (state == A2dpSinkNativeInterface.AUDIO_STATE_STARTED) {
            sendEmptyMessage(SRC_STR_START);
        } else if (state == A2dpSinkNativeInterface.AUDIO_STATE_STOPPED
                || state == A2dpSinkNativeInterface.AUDIO_STATE_REMOTE_SUSPEND) {
            sendEmptyMessage(SRC_STR_STOP);
        } else {
            Log.w(
                    TAG,
                    "onAudioStateChanged("
                            + ("state=" + A2dpSinkNativeInterface.audioStateToString(state))
                            + "): State unhandled");
        }
    }

    @Override
    public void handleMessage(Message message) {
        Log.d(TAG, "process message: " + message.what + ", audioFocus=" + mAudioFocus);
        switch (message.what) {
            case SRC_STR_START -> {
                mStreamAvailable = true;
                removeMessages(RELEASE_TRANSIENT_FOCUS);
                if (isTvDevice()) {
                    requestAudioFocusIfNone();
                } else if (shouldRequestFocus()) {
                    // The remote streams without (yet) playing media: an app's alert or prompt.
                    // Take focus only for the stream, so the local source pauses and resumes
                    // after it. Playback the remote reports as PLAYING upgrades to full focus.
                    requestTransientAudioFocusIfNone();
                }
            }
            // Audio stream has stopped, maintain focus but stop avrcp updates. Transient focus
            // taken for the stream is handed back once the stream stays stopped.
            case SRC_STR_STOP -> {
                removeMessages(UPGRADE_TRANSIENT_FOCUS);
                if (mAudioFocus == AudioManager.AUDIOFOCUS_GAIN_TRANSIENT) {
                    sendEmptyMessageDelayed(
                            RELEASE_TRANSIENT_FOCUS, RELEASE_TRANSIENT_FOCUS_DELAY_MS);
                }
            }
            case RELEASE_TRANSIENT_FOCUS -> {
                removeMessages(UPGRADE_TRANSIENT_FOCUS);
                if (mAudioFocus == AudioManager.AUDIOFOCUS_GAIN_TRANSIENT) {
                    Log.i(TAG, "Remote stream ended, releasing transient audio focus");
                    abandonAudioFocus();
                }
            }
            case UPGRADE_TRANSIENT_FOCUS -> {
                if (mAudioFocus == AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                        && !hasMessages(RELEASE_TRANSIENT_FOCUS)) {
                    Log.i(TAG, "Remote keeps playing, upgrading to full audio focus");
                    requestAudioFocusIfNone();
                }
            }
            // Local play command, gain focus and start avrcp updates.
            case SNK_PLAY -> requestAudioFocusIfNone();
            // Local pause command, maintain focus but stop avrcp updates.
            case SNK_PAUSE -> mStreamAvailable = false;
            // Remote play command.
            case SRC_PLAY -> {
                mStreamAvailable = true;
                if (Util.isIotDevice(mAdapterService) || isTvDevice()) {
                    requestAudioFocusIfNone();
                } else if (shouldRequestFocus()) {
                    requestFocusForRemotePlayback();
                }
            }
            // Remote pause command, stop avrcp updates. Playback that stops before it got full
            // focus was a prompt: keep the transient focus until the stream ends.
            case SRC_PAUSE -> {
                mStreamAvailable = false;
                removeMessages(UPGRADE_TRANSIENT_FOCUS);
            }
            // Local play request (play, skip, prepare from the media session): full focus now.
            case REQUEST_FOCUS -> requestAudioFocusIfNone();
            // Remote device has disconnected, restore everything to default state.
            case DISCONNECT -> mStreamAvailable = false;

            case AUDIO_FOCUS_CHANGE -> {
                final int focusChangeCode = (int) message.obj;
                Log.d(
                        TAG,
                        "New audioFocus =  "
                                + focusChangeCode
                                + " Previous audio focus = "
                                + mAudioFocus);
                mAudioFocus = focusChangeCode;
                // message.obj is the newly granted audio focus.
                switch (mAudioFocus) {
                    // Begin playing audio
                    case AudioManager.AUDIOFOCUS_GAIN -> startFluorideStreaming();

                    // Play a remote alert, without becoming the media key target.
                    case AudioManager.AUDIOFOCUS_GAIN_TRANSIENT -> {
                        mNativeInterface.informAudioFocusState(STATE_FOCUS_GRANTED);
                        mNativeInterface.informAudioTrackGain(1.0f);
                    }

                    // Make the volume duck.
                    case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                        int duckPercent =
                                mAdapterService
                                        .getResources()
                                        .getInteger(R.integer.a2dp_sink_duck_percent);
                        if (duckPercent < 0 || duckPercent > 100) {
                            Log.e(TAG, "Invalid duck percent using default.");
                            duckPercent = DEFAULT_DUCK_PERCENT;
                        }
                        float duckRatio = (duckPercent / 100.0f);
                        Log.d(TAG, "Setting reduce gain on transient loss gain=" + duckRatio);
                        setFluorideAudioTrackGain(duckRatio);
                    }

                    // Temporary loss of focus. Set gain to zero.
                    case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> setFluorideAudioTrackGain(0);
                    // Permanent loss of focus probably due to another audio app, abandon focus
                    case AudioManager.AUDIOFOCUS_LOSS -> abandonAudioFocus();
                    default -> {} // Nothing to do
                }

                // Route new focus state to AVRCP Controller to handle media player states
                mAdapterService
                        .getAvrcpControllerService()
                        .ifPresentOrElse(
                                avrcpController ->
                                        avrcpController.onAudioFocusStateChanged(focusChangeCode),
                                () ->
                                        Log.w(
                                                TAG,
                                                "AVRCP Controller Service not available to send"
                                                        + " focus events to."));
            }
            default -> Log.w(TAG, "Received unexpected event: " + message.what);
        }
    }

    /** Utility functions. */
    private void requestAudioFocusIfNone() {
        Log.d(TAG, "requestAudioFocusIfNone()");
        removeMessages(RELEASE_TRANSIENT_FOCUS);
        removeMessages(UPGRADE_TRANSIENT_FOCUS);
        if (mAudioFocus != AudioManager.AUDIOFOCUS_GAIN) {
            requestAudioFocus(); // also upgrades transient focus
        }
    }

    /**
     * Playback the remote started (it reports PLAYING): play it now with transient focus, and
     * take full focus once it has kept playing for UPGRADE_TRANSIENT_FOCUS_DELAY_MS.
     */
    private void requestFocusForRemotePlayback() {
        if (mAudioFocus == AudioManager.AUDIOFOCUS_GAIN) {
            return;
        }
        removeMessages(RELEASE_TRANSIENT_FOCUS);
        requestTransientAudioFocusIfNone();
        if (mAudioFocus == AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                && !hasMessages(UPGRADE_TRANSIENT_FOCUS)) {
            sendEmptyMessageDelayed(UPGRADE_TRANSIENT_FOCUS, UPGRADE_TRANSIENT_FOCUS_DELAY_MS);
        }
    }

    private void requestTransientAudioFocusIfNone() {
        Log.d(TAG, "requestTransientAudioFocusIfNone()");
        if (mAudioFocus == AudioManager.AUDIOFOCUS_NONE) {
            requestAudioFocus(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT);
        }
    }

    private synchronized int requestAudioFocus() {
        return requestAudioFocus(AudioManager.AUDIOFOCUS_GAIN);
    }

    private synchronized int requestAudioFocus(int focusGain) {
        Log.d(TAG, "requestAudioFocus()");
        // Bluetooth A2DP may carry Music, Audio Books, Navigation, or other sounds so mark content
        // type unknown.
        AudioAttributes streamAttributes =
                new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                        .build();
        // Bluetooth ducking is handled at the native layer at the request of AudioManager.
        AudioFocusRequest focusRequest =
                new AudioFocusRequest.Builder(focusGain)
                        .setAudioAttributes(streamAttributes)
                        .setOnAudioFocusChangeListener(mAudioFocusListener, this)
                        .build();
        int focusRequestStatus = mAudioManager.requestAudioFocus(focusRequest);
        // If the request is granted begin streaming immediately and schedule an upgrade.
        if (focusRequestStatus == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            mAudioFocus = focusGain;
            final Message a2dpSinkStreamHandlerMessage =
                    A2dpSinkStreamHandler.this.obtainMessage(AUDIO_FOCUS_CHANGE, mAudioFocus);
            A2dpSinkStreamHandler.this.sendMessageAtFrontOfQueue(a2dpSinkStreamHandlerMessage);
        } else {
            Log.e(TAG, "Audio focus was not granted:" + focusRequestStatus);
        }
        return focusRequestStatus;
    }

    /**
     * Plays a silent audio sample so that MediaSessionService will be aware of the fact that
     * Bluetooth is playing audio.
     *
     * <p>Creates a new MediaPlayer if one does not already exist. Repeat calls to this function are
     * safe and will result in the silent audio sample again.
     *
     * <p>This allows the MediaSession in AVRCP Controller to be routed media key events, if we've
     * chosen to use it.
     */
    private synchronized void requestMediaKeyFocus() {
        Log.d(TAG, "requestMediaKeyFocus()");
        if (mMediaPlayer == null) {
            AudioAttributes attrs =
                    new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build();

            mMediaPlayer =
                    MediaPlayer.create(
                            mAdapterService,
                            R.raw.silent,
                            attrs,
                            mAudioManager.generateAudioSessionId());
            if (mMediaPlayer == null) {
                Log.e(TAG, "Failed to initialize media player. You may not get media key events");
                return;
            }

            mMediaPlayer.setLooping(false);
            mMediaPlayer.setOnErrorListener(
                    (mp, what, extra) -> {
                        Log.e(TAG, "Silent media player error: " + what + ", " + extra);
                        releaseMediaKeyFocus();
                        return false;
                    });
        }

        mMediaPlayer.start();
    }

    private synchronized void abandonAudioFocus() {
        Log.d(TAG, "abandonAudioFocus()");
        stopFluorideStreaming();
        mAudioManager.abandonAudioFocus(mAudioFocusListener);
        mAudioFocus = AudioManager.AUDIOFOCUS_NONE;
    }

    /**
     * Destroys the silent audio sample MediaPlayer, notifying MediaSessionService of the fact we're
     * no longer playing audio.
     */
    private synchronized void releaseMediaKeyFocus() {
        Log.d(TAG, "releaseMediaKeyFocus()");
        if (mMediaPlayer == null) {
            return;
        }
        mMediaPlayer.stop();
        mMediaPlayer.release();
        mMediaPlayer = null;
    }

    private void startFluorideStreaming() {
        mNativeInterface.informAudioFocusState(STATE_FOCUS_GRANTED);
        mNativeInterface.informAudioTrackGain(1.0f);
        requestMediaKeyFocus();
    }

    private void stopFluorideStreaming() {
        releaseMediaKeyFocus();
        mNativeInterface.informAudioFocusState(STATE_FOCUS_LOST);
    }

    private void setFluorideAudioTrackGain(float gain) {
        mNativeInterface.informAudioTrackGain(gain);
    }

    private boolean isTvDevice() {
        return mAdapterService
                .getPackageManager()
                .hasSystemFeature(PackageManager.FEATURE_LEANBACK);
    }

    private boolean shouldRequestFocus() {
        return mAdapterService
                .getResources()
                .getBoolean(R.bool.a2dp_sink_automatically_request_audio_focus);
    }
}
