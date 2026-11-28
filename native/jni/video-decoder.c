// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

#include "video-decoder.h"

#include <jni.h>

#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <android/native_window_jni.h>

#include <chiaki/session.h>
#include <chiaki/time.h>

#include <dlfcn.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

#define INPUT_BUFFER_TIMEOUT_MS 10
// (fast recovery: a keyframe asked for at most this often; the PS5 sends it within a few frames)
#define IDR_REQUEST_INTERVAL_MS 250

#define STAT_ADD(decoder, field, n) __atomic_fetch_add(&(decoder)->stats.field, (uint64_t)(n), __ATOMIC_RELAXED)

static void *android_chiaki_video_decoder_output_thread_func(void *user);

ChiakiErrorCode android_chiaki_video_decoder_init(AndroidChiakiVideoDecoder *decoder, ChiakiLog *log, int32_t target_width, int32_t target_height, ChiakiCodec codec)
{
	decoder->log = log;
	decoder->codec = NULL;
	decoder->timestamp_cur = 0;
	decoder->target_width = target_width;
	decoder->target_height = target_height;
	decoder->target_codec = codec;
	decoder->shutdown_output = false;
	decoder->software = false;
	decoder->low_latency = false;
	decoder->fast_recovery = false;
	decoder->session = NULL;
	decoder->idr_last_ms = 0;
	decoder->name[0] = '\0';
	memset(&decoder->stats, 0, sizeof(decoder->stats));
	memset(decoder->queued_ns, 0, sizeof(decoder->queued_ns));
	return chiaki_mutex_init(&decoder->codec_mutex, false);
}

static void kill_decoder(AndroidChiakiVideoDecoder *decoder)
{
	chiaki_mutex_lock(&decoder->codec_mutex);
	decoder->shutdown_output = true;
	ssize_t codec_buf_index = AMediaCodec_dequeueInputBuffer(decoder->codec, 1000);
	if(codec_buf_index >= 0)
	{
		CHIAKI_LOGI(decoder->log, "Video Decoder sending EOS buffer");
		AMediaCodec_queueInputBuffer(decoder->codec, (size_t)codec_buf_index, 0, 0, decoder->timestamp_cur++, AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM);
		AMediaCodec_stop(decoder->codec);
		chiaki_mutex_unlock(&decoder->codec_mutex);
		chiaki_thread_join(&decoder->output_thread, NULL);
	}
	else
	{
		CHIAKI_LOGE(decoder->log, "Failed to get input buffer for shutting down Video Decoder!");
		AMediaCodec_stop(decoder->codec);
		chiaki_mutex_unlock(&decoder->codec_mutex);
	}
	AMediaCodec_delete(decoder->codec);
	decoder->codec = NULL;
	decoder->shutdown_output = false;
}

void android_chiaki_video_decoder_fini(AndroidChiakiVideoDecoder *decoder)
{
	if(decoder->codec)
		kill_decoder(decoder);
	chiaki_mutex_fini(&decoder->codec_mutex);
}

static uint64_t now_ns(void)
{
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

/** The codec's own name (Android 9+'s AMediaCodec_getName, looked up: the library is built for Android 8). */
static void codec_name(AndroidChiakiVideoDecoder *decoder, const char *fallback)
{
	typedef media_status_t (*get_name_fn)(AMediaCodec *, char **);
	typedef void (*release_name_fn)(AMediaCodec *, char *);
	get_name_fn get_name = (get_name_fn)dlsym(RTLD_DEFAULT, "AMediaCodec_getName");
	release_name_fn release_name = (release_name_fn)dlsym(RTLD_DEFAULT, "AMediaCodec_releaseName");
	char *name = NULL;
	if(get_name && get_name(decoder->codec, &name) == AMEDIA_OK && name)
	{
		snprintf(decoder->name, sizeof(decoder->name), "%s", name);
		if(release_name)
			release_name(decoder->codec, name);
		return;
	}
	snprintf(decoder->name, sizeof(decoder->name), "%s", fallback);
}

/** MediaCodec's own software decoder for the codec (Codec2's, else the older OMX one), or NULL. */
static AMediaCodec *create_software_codec(AndroidChiakiVideoDecoder *decoder, bool h265)
{
	static const char *const avc[] = { "c2.android.avc.decoder", "OMX.google.h264.decoder" };
	static const char *const hevc[] = { "c2.android.hevc.decoder", "OMX.google.hevc.decoder" };
	const char *const *names = h265 ? hevc : avc;
	for(size_t i = 0; i < 2; i++)
	{
		AMediaCodec *codec = AMediaCodec_createCodecByName(names[i]);
		if(codec)
		{
			CHIAKI_LOGI(decoder->log, "Software decoder %s", names[i]);
			return codec;
		}
	}
	CHIAKI_LOGW(decoder->log, "No software decoder for %s on this phone: the default decoder instead", h265 ? "H.265" : "H.264");
	return NULL;
}

static AMediaFormat *decoder_format(AndroidChiakiVideoDecoder *decoder, const char *mime, bool low_latency)
{
	AMediaFormat *format = AMediaFormat_new();
	AMediaFormat_setString(format, AMEDIAFORMAT_KEY_MIME, mime);
	AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_WIDTH, decoder->target_width);
	AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_HEIGHT, decoder->target_height);
	if(low_latency)
	{
		// Android 11's KEY_LOW_LATENCY, then the vendors' own keys (as Moonlight sets them); a decoder
		// ignores the keys it doesn't know. (Strings: the NDK's key constants are newer than Android 8.)
		AMediaFormat_setInt32(format, "low-latency", 1);
		AMediaFormat_setInt32(format, "vendor.qti-ext-dec-low-latency.enable", 1); // Qualcomm
		AMediaFormat_setInt32(format, "vendor.qti-ext-dec-picture-order.enable", 1);
		AMediaFormat_setInt32(format, "vendor.rtc-ext-dec-low-latency.enable", 1); // Samsung Exynos
		AMediaFormat_setInt32(format, "vendor.low-latency.enable", 1); // MediaTek
		AMediaFormat_setInt32(format, "vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-req", 1); // HiSilicon
		AMediaFormat_setInt32(format, "vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-rdy", -1);
		AMediaFormat_setInt32(format, "priority", 0); // realtime
	}
	return format;
}

void android_chiaki_video_decoder_set_surface(AndroidChiakiVideoDecoder *decoder, JNIEnv *env, jobject surface)
{
	chiaki_mutex_lock(&decoder->codec_mutex);

	if(!surface)
	{
		if(decoder->codec)
		{
			kill_decoder(decoder);
			CHIAKI_LOGI(decoder->log, "Decoder shut down after surface was removed");
		}
		return;
	}

	if(decoder->codec)
	{
#if __ANDROID_API__ >= 23
		CHIAKI_LOGI(decoder->log, "Video decoder already initialized, swapping surface");
		ANativeWindow *new_window = surface ? ANativeWindow_fromSurface(env, surface) : NULL;
		AMediaCodec_setOutputSurface(decoder->codec, new_window);
		ANativeWindow_release(decoder->window);
		decoder->window = new_window;
#else
		CHIAKI_LOGE(decoder->log, "Video Decoder already initialized");
#endif
		goto beach;
	}

	decoder->window = ANativeWindow_fromSurface(env, surface);

	bool h265 = chiaki_codec_is_h265(decoder->target_codec);
	const char *mime = h265 ? "video/hevc" : "video/avc";
	CHIAKI_LOGI(decoder->log, "Initializing decoder with mime %s", mime);

	decoder->codec = decoder->software ? create_software_codec(decoder, h265) : NULL;
	bool software = decoder->codec != NULL;
	if(!decoder->codec)
		decoder->codec = AMediaCodec_createDecoderByType(mime);
	if(!decoder->codec)
	{
		CHIAKI_LOGE(decoder->log, "Failed to create AMediaCodec for mime type %s", mime);
		goto error_surface;
	}

	bool low_latency = decoder->low_latency && !software;
	AMediaFormat *format = decoder_format(decoder, mime, low_latency);
	media_status_t r = AMediaCodec_configure(decoder->codec, format, decoder->window, NULL, 0);
	AMediaFormat_delete(format);
	if(r != AMEDIA_OK && low_latency)
	{
		// (a decoder that refuses the low-latency keys: as without them)
		CHIAKI_LOGW(decoder->log, "AMediaCodec_configure() with the low-latency keys failed: %d, trying without", (int)r);
		low_latency = false;
		format = decoder_format(decoder, mime, false);
		r = AMediaCodec_configure(decoder->codec, format, decoder->window, NULL, 0);
		AMediaFormat_delete(format);
	}
	if(r != AMEDIA_OK)
	{
		CHIAKI_LOGE(decoder->log, "AMediaCodec_configure() failed: %d", (int)r);
		goto error_codec;
	}

	r = AMediaCodec_start(decoder->codec);
	if(r != AMEDIA_OK)
	{
		CHIAKI_LOGE(decoder->log, "AMediaCodec_start() failed: %d", (int)r);
		goto error_codec;
	}
	codec_name(decoder, mime);
	CHIAKI_LOGI(decoder->log, "Decoder %s%s", decoder->name, low_latency ? " (low latency)" : "");

	ChiakiErrorCode err = chiaki_thread_create(&decoder->output_thread, android_chiaki_video_decoder_output_thread_func, decoder);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(decoder->log, "Failed to create output thread for AMediaCodec");
		goto error_codec;
	}

	goto beach;

error_codec:
	AMediaCodec_delete(decoder->codec);
	decoder->codec = NULL;

error_surface:
	ANativeWindow_release(decoder->window);
	decoder->window = NULL;

beach:
	chiaki_mutex_unlock(&decoder->codec_mutex);
}

/** Fast recovery: a keyframe from the PS5 at once (not more often than IDR_REQUEST_INTERVAL_MS). On chiaki's video thread. */
static void request_keyframe(AndroidChiakiVideoDecoder *decoder, const char *why)
{
	if(!decoder->fast_recovery || !decoder->session)
		return;
	uint64_t now = chiaki_time_now_monotonic_ms();
	if(decoder->idr_last_ms && now - decoder->idr_last_ms < IDR_REQUEST_INTERVAL_MS)
		return;
	decoder->idr_last_ms = now;
	ChiakiErrorCode err = chiaki_session_request_idr(decoder->session);
	if(err == CHIAKI_ERR_SUCCESS)
	{
		STAT_ADD(decoder, idr_requests, 1);
		CHIAKI_LOGI(decoder->log, "Fast recovery: keyframe requested (%s)", why);
	}
	else
		CHIAKI_LOGW(decoder->log, "Fast recovery: the keyframe request failed: %s", chiaki_error_string(err));
}

bool android_chiaki_video_decoder_video_sample(uint8_t *buf, size_t buf_size, int32_t frames_lost, bool frame_recovered, void *user)
{
	bool r = true;
	AndroidChiakiVideoDecoder *decoder = user;
	STAT_ADD(decoder, samples, 1);
	STAT_ADD(decoder, bytes, buf_size);
	if(frames_lost > 0)
	{
		STAT_ADD(decoder, frames_lost, frames_lost);
		request_keyframe(decoder, frame_recovered ? "frames lost, reference replaced" : "frames lost");
	}
	chiaki_mutex_lock(&decoder->codec_mutex);

	if(!decoder->codec)
	{
		CHIAKI_LOGE(decoder->log, "Received video data, but decoder is not initialized!");
		goto beach;
	}

	while(buf_size > 0)
	{
		ssize_t codec_buf_index = AMediaCodec_dequeueInputBuffer(decoder->codec, INPUT_BUFFER_TIMEOUT_MS * 1000);
		if(codec_buf_index < 0)
		{
			CHIAKI_LOGE(decoder->log, "Failed to get input buffer");
			STAT_ADD(decoder, bad, 1);
			r = false;
			goto beach;
		}

		size_t codec_buf_size;
		uint8_t *codec_buf = AMediaCodec_getInputBuffer(decoder->codec, (size_t)codec_buf_index, &codec_buf_size);
		size_t codec_sample_size = buf_size;
		if(codec_sample_size > codec_buf_size)
		{
			//CHIAKI_LOGD(decoder->log, "Sample is bigger than buffer, splitting");
			codec_sample_size = codec_buf_size;
		}
		memcpy(codec_buf, buf, codec_sample_size);
		uint64_t ts = decoder->timestamp_cur++;
		decoder->queued_ns[ts % VIDEO_DECODER_QUEUED_RING] = now_ns();
		media_status_t r = AMediaCodec_queueInputBuffer(decoder->codec, (size_t)codec_buf_index, 0, codec_sample_size, ts, 0); // timestamp just raised by 1 for maximum realtime
		if(r != AMEDIA_OK)
		{
			CHIAKI_LOGE(decoder->log, "AMediaCodec_queueInputBuffer() failed: %d", (int)r);
			STAT_ADD(decoder, bad, 1);
		}
		buf += codec_sample_size;
		buf_size -= codec_sample_size;

	}

beach:
	chiaki_mutex_unlock(&decoder->codec_mutex);
	// (a frame the decoder couldn't take: what follows can't be decoded right until a keyframe)
	if(!r)
		request_keyframe(decoder, "a frame the decoder couldn't take");
	return r;
}

void android_chiaki_video_decoder_get_stats(AndroidChiakiVideoDecoder *decoder, AndroidChiakiVideoStats *out)
{
	out->samples = __atomic_load_n(&decoder->stats.samples, __ATOMIC_RELAXED);
	out->bytes = __atomic_load_n(&decoder->stats.bytes, __ATOMIC_RELAXED);
	out->frames_lost = __atomic_load_n(&decoder->stats.frames_lost, __ATOMIC_RELAXED);
	out->bad = __atomic_load_n(&decoder->stats.bad, __ATOMIC_RELAXED);
	out->decoded = __atomic_load_n(&decoder->stats.decoded, __ATOMIC_RELAXED);
	out->decode_us = __atomic_load_n(&decoder->stats.decode_us, __ATOMIC_RELAXED);
	out->decode_count = __atomic_load_n(&decoder->stats.decode_count, __ATOMIC_RELAXED);
	out->idr_requests = __atomic_load_n(&decoder->stats.idr_requests, __ATOMIC_RELAXED);
}

static void *android_chiaki_video_decoder_output_thread_func(void *user)
{
	AndroidChiakiVideoDecoder *decoder = user;

	while(1)
	{
		AMediaCodecBufferInfo info;
		ssize_t status = AMediaCodec_dequeueOutputBuffer(decoder->codec, &info, -1);
		if(status >= 0)
		{
			if(info.size != 0)
			{
				STAT_ADD(decoder, decoded, 1);
				uint64_t queued = decoder->queued_ns[(uint64_t)info.presentationTimeUs % VIDEO_DECODER_QUEUED_RING];
				uint64_t now = now_ns();
				// (a stamp already overwritten by a newer sample's is left out: it was over 60 frames late)
				if(queued && now > queued && now - queued < 2000000000ull)
				{
					STAT_ADD(decoder, decode_us, (now - queued) / 1000);
					STAT_ADD(decoder, decode_count, 1);
				}
			}
			AMediaCodec_releaseOutputBuffer(decoder->codec, (size_t)status, info.size != 0);
			if(info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM)
			{
				CHIAKI_LOGI(decoder->log, "AMediaCodec reported EOS");
				break;
			}
		}
		else
		{
			chiaki_mutex_lock(&decoder->codec_mutex);
			bool shutdown = decoder->shutdown_output;
			chiaki_mutex_unlock(&decoder->codec_mutex);
			if(shutdown)
			{
				CHIAKI_LOGI(decoder->log, "Video Decoder Output Thread detected shutdown after reported error");
				break;
			}
		}
	}

	CHIAKI_LOGI(decoder->log, "Video Decoder Output Thread exiting");

	return NULL;
}
