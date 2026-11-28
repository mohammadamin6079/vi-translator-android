// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

#ifndef CHIAKI_JNI_VIDEO_DECODER_H
#define CHIAKI_JNI_VIDEO_DECODER_H

#include <jni.h>

#include <chiaki/thread.h>
#include <chiaki/log.h>

typedef struct AMediaCodec AMediaCodec;
typedef struct ANativeWindow ANativeWindow;
typedef struct chiaki_session_t ChiakiSession;

// When each of the last input samples was queued (by its timestamp), for the decode time.
#define VIDEO_DECODER_QUEUED_RING 64

/** The stream's numbers for the app's stream line (all since the stream started). */
typedef struct android_chiaki_video_stats_t
{
	uint64_t samples; // frames chiaki gave the decoder
	uint64_t bytes; // their bytes
	uint64_t frames_lost; // frames chiaki reported lost
	uint64_t bad; // frames the decoder couldn't take (no input buffer, queueing failed)
	uint64_t decoded; // pictures the decoder gave out
	uint64_t decode_us; // time from queueing to the picture, summed over decode_count
	uint64_t decode_count;
	uint64_t idr_requests; // keyframes asked for (fast recovery)
} AndroidChiakiVideoStats;

typedef struct android_chiaki_video_decoder_t
{
	ChiakiLog *log;
	ChiakiMutex codec_mutex;
	AMediaCodec *codec;
	ANativeWindow *window;
	uint64_t timestamp_cur;
	ChiakiThread output_thread;
	bool shutdown_output;
	int32_t target_width;
	int32_t target_height;
	ChiakiCodec target_codec;

	// the app's stream options (set after init, before the surface; all off: as before them)
	bool software; // MediaCodec's own software decoder (c2.android / OMX.google) when the phone has it
	bool low_latency; // the low-latency keys on the hardware decoder (Android 11's, and the vendors')
	bool fast_recovery; // a keyframe asked for at once after lost frames or a frame the decoder couldn't take
	ChiakiSession *session; // for the keyframe request (set once the session exists)
	uint64_t idr_last_ms;

	char name[96]; // the decoder in use
	AndroidChiakiVideoStats stats;
	uint64_t queued_ns[VIDEO_DECODER_QUEUED_RING];
} AndroidChiakiVideoDecoder;

ChiakiErrorCode android_chiaki_video_decoder_init(AndroidChiakiVideoDecoder *decoder, ChiakiLog *log, int32_t target_width, int32_t target_height, ChiakiCodec codec);
void android_chiaki_video_decoder_fini(AndroidChiakiVideoDecoder *decoder);
void android_chiaki_video_decoder_set_surface(AndroidChiakiVideoDecoder *decoder, JNIEnv *env, jobject surface);
void android_chiaki_video_decoder_get_stats(AndroidChiakiVideoDecoder *decoder, AndroidChiakiVideoStats *out);
bool android_chiaki_video_decoder_video_sample(uint8_t *buf, size_t buf_size, int32_t frames_lost, bool frame_recovered, void *user);

#endif