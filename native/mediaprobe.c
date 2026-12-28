/*
 * mediaprobe - prints what is inside a video file, plus the positions of its
 * keyframes, as tab separated lines. Linked against the same FFmpeg libraries
 * as the converter so both always agree about a file.
 *
 * usage: mediaprobe [--scan] <input>
 *
 * --scan reads the whole file to find keyframes when the container has no
 * index (transport streams, MKVs without cues).
 */
#include <inttypes.h>
#include <stdio.h>
#include <string.h>

#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/display.h>
#include <libavutil/pixdesc.h>

static void clean(const char *s) {
    for (; s && *s; s++) putchar((*s == '\t' || *s == '\n' || *s == '\r') ? ' ' : *s);
}

static const char *tag(AVDictionary *d, const char *key) {
    AVDictionaryEntry *e = av_dict_get(d, key, NULL, 0);
    return e ? e->value : "";
}

static double file_start(AVFormatContext *f) {
    return f->start_time == AV_NOPTS_VALUE ? 0.0 : f->start_time / (double) AV_TIME_BASE;
}

/* Phones store portrait video sideways with a rotation flag. */
static int rotation(const AVCodecParameters *p) {
    for (int i = 0; i < p->nb_coded_side_data; i++) {
        if (p->coded_side_data[i].type == AV_PKT_DATA_DISPLAYMATRIX) {
            double r = av_display_rotation_get((const int32_t *) p->coded_side_data[i].data);
            return r == r ? (((int) r % 360) + 360) % 360 : 0;
        }
    }
    return 0;
}

/*
 * MP4 indexes hold decode times. Players and seeking use presentation times,
 * so measure the fixed gap between the two on the first keyframe.
 */
static double index_offset(AVFormatContext *f, int video) {
    double offset = 0.0;
    if (!strstr(f->iformat->name, "mp4")) return offset;
    AVPacket *pkt = av_packet_alloc();
    for (int tries = 0; tries < 2000 && av_read_frame(f, pkt) >= 0; tries++) {
        int found = pkt->stream_index == video && (pkt->flags & AV_PKT_FLAG_KEY);
        if (found && pkt->pts != AV_NOPTS_VALUE && pkt->dts != AV_NOPTS_VALUE)
            offset = (pkt->pts - pkt->dts) * av_q2d(f->streams[video]->time_base);
        av_packet_unref(pkt);
        if (found) break;
    }
    av_packet_free(&pkt);
    return offset;
}

int main(int argc, char **argv) {
    int scan = 0;
    const char *input = NULL;
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "--scan")) scan = 1;
        else input = argv[i];
    }
    if (!input) {
        fprintf(stderr, "usage: mediaprobe [--scan] <input>\n");
        return 2;
    }

    av_log_set_level(AV_LOG_ERROR);
    avformat_network_init();

    AVFormatContext *f = NULL;
    int ret = avformat_open_input(&f, input, NULL, NULL);
    if (ret < 0) {
        fprintf(stderr, "cannot open: %s\n", av_err2str(ret));
        return 1;
    }
    ret = avformat_find_stream_info(f, NULL);
    if (ret < 0) {
        fprintf(stderr, "cannot read streams: %s\n", av_err2str(ret));
        return 1;
    }

    const double start = file_start(f);
    double duration = f->duration == AV_NOPTS_VALUE ? 0.0 : f->duration / (double) AV_TIME_BASE;

    int video = -1;
    int scanned_frames = 0;
    double scanned_start = -1.0;
    for (unsigned i = 0; i < f->nb_streams; i++) {
        AVStream *s = f->streams[i];
        if (s->codecpar->codec_type == AVMEDIA_TYPE_VIDEO &&
            !(s->disposition & AV_DISPOSITION_ATTACHED_PIC)) {
            video = (int) i;
            break;
        }
    }

    /* The Matroska demuxer only loads its index on the first seek. */
    if (!scan && video >= 0 && f->pb && (f->pb->seekable & AVIO_SEEKABLE_NORMAL)) {
        int64_t ts = f->start_time == AV_NOPTS_VALUE ? 0 : f->start_time;
        avformat_seek_file(f, -1, INT64_MIN, ts, INT64_MAX, 0);
    }

    printf("format\t%s\n", f->iformat->name);

    for (unsigned i = 0; i < f->nb_streams; i++) {
        AVStream *s = f->streams[i];
        AVCodecParameters *p = s->codecpar;
        const char *codec = avcodec_get_name(p->codec_id);
        int is_default = !!(s->disposition & AV_DISPOSITION_DEFAULT);
        int is_forced = !!(s->disposition & AV_DISPOSITION_FORCED);

        if (p->codec_type == AVMEDIA_TYPE_VIDEO) {
            if ((int) i != video) continue;
            const AVPixFmtDescriptor *d = av_pix_fmt_desc_get(p->format);
            AVRational r = s->avg_frame_rate.num ? s->avg_frame_rate : s->r_frame_rate;
            int interlaced = p->field_order != AV_FIELD_UNKNOWN &&
                             p->field_order != AV_FIELD_PROGRESSIVE;
            int hdr = p->color_trc == AVCOL_TRC_SMPTE2084 || p->color_trc == AVCOL_TRC_ARIB_STD_B67;
            printf("video\t%u\t%s\t%d\t%d\t%d\t%d\t%s\t%.6f\t%d\t%d\t%d\t%.6f\n", i, codec, p->profile,
                   p->level, p->width, p->height, d ? d->name : "",
                   r.den ? av_q2d(r) : 0.0, interlaced, hdr, rotation(p),
                   p->sample_aspect_ratio.num ? av_q2d(p->sample_aspect_ratio) : 1.0);
        } else if (p->codec_type == AVMEDIA_TYPE_AUDIO) {
            printf("audio\t%u\t%s\t%d\t%d\t%d\t%d\t", i, codec, p->profile,
                   p->ch_layout.nb_channels, p->sample_rate, is_default);
            clean(tag(s->metadata, "language"));
            putchar('\t');
            clean(tag(s->metadata, "title"));
            putchar('\n');
        } else if (p->codec_type == AVMEDIA_TYPE_SUBTITLE) {
            const AVCodecDescriptor *cd = avcodec_descriptor_get(p->codec_id);
            int text = cd && (cd->props & AV_CODEC_PROP_TEXT_SUB);
            printf("subtitle\t%u\t%s\t%d\t%d\t%d\t", i, codec, text, is_default, is_forced);
            clean(tag(s->metadata, "language"));
            putchar('\t');
            clean(tag(s->metadata, "title"));
            putchar('\n');
        }
    }

    if (video >= 0) {
        AVStream *s = f->streams[video];
        int n = avformat_index_get_entries_count(s);
        double offset = scan ? 0.0 : index_offset(f, video);
        printf("keyframes");
        for (int i = 0; i < n && !scan; i++) {
            const AVIndexEntry *e = avformat_index_get_entry(s, i);
            if (!(e->flags & AVINDEX_KEYFRAME) || (e->flags & AVINDEX_DISCARD_FRAME)) continue;
            printf("\t%.6f", e->timestamp * av_q2d(s->time_base) - start + offset);
        }
        if (scan) {
            AVPacket *pkt = av_packet_alloc();
            int64_t last = AV_NOPTS_VALUE;
            int64_t first_key = AV_NOPTS_VALUE;
            int before_key = 0;
            for (unsigned i = 0; i < f->nb_streams; i++)
                if ((int) i != video) f->streams[i]->discard = AVDISCARD_ALL;
            while (av_read_frame(f, pkt) >= 0) {
                if (pkt->stream_index == video) {
                    int64_t ts = pkt->pts != AV_NOPTS_VALUE ? pkt->pts : pkt->dts;
                    scanned_frames++;
                    if (first_key == AV_NOPTS_VALUE) {
                        if (pkt->flags & AV_PKT_FLAG_KEY) first_key = ts;
                        else before_key++;
                    }
                    if (ts != AV_NOPTS_VALUE) {
                        if (last == AV_NOPTS_VALUE || ts > last) last = ts;
                        if (pkt->flags & AV_PKT_FLAG_KEY)
                            printf("\t%.6f", ts * av_q2d(s->time_base) - start);
                    }
                }
                av_packet_unref(pkt);
            }
            if (last != AV_NOPTS_VALUE) {
                double end = last * av_q2d(s->time_base) - start;
                if (end > duration) duration = end;
            }
            av_packet_free(&pkt);
            if (first_key != AV_NOPTS_VALUE && !before_key) scanned_start = first_key * av_q2d(s->time_base);
        }
        putchar('\n');
        /* Lets the app check that converted segments were cut on exactly the right frame. */
        if (scan) printf("scanned\t%d\t%.6f\n", scanned_frames, scanned_start);
    }

    printf("duration\t%.6f\n", duration);
    printf("end\n");
    avformat_close_input(&f);
    return 0;
}
