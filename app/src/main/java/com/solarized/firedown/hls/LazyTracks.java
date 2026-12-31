package com.solarized.firedown.hls;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.DataReader;
import androidx.media3.common.Format;
import androidx.media3.common.ParserException;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.ts.ElementaryStreamReader;
import androidx.media3.extractor.ts.TsPayloadReader;

import java.io.IOException;

/**
 * An elementary-stream reader whose track is asked for only when the reader
 * first emits a format, for a stream type that means two things (0x82: DTS on
 * Blu-ray, SCTE-27 subtitles elsewhere). Media3 readers ask for their track
 * in {@code createTracks}, and the remuxer gives the first track of a type to
 * the download: a subtitle stream read as DTS would take the place of the
 * real audio and never produce a sample. Through this wrapper it never asks.
 */
@OptIn(markerClass = UnstableApi.class)
final class LazyTracks implements ElementaryStreamReader {

    private final ElementaryStreamReader reader;

    LazyTracks(ElementaryStreamReader reader) {
        this.reader = reader;
    }

    @Override
    public void seek() {
        reader.seek();
    }

    @Override
    public void createTracks(ExtractorOutput extractorOutput, TsPayloadReader.TrackIdGenerator idGenerator) {
        reader.createTracks(new ExtractorOutput() {
            @Override
            public TrackOutput track(int id, int type) {
                return new Lazy(extractorOutput, id, type);
            }

            @Override
            public void endTracks() {
                // TsExtractor ends the tracks itself.
            }

            @Override
            public void seekMap(SeekMap seekMap) {
                extractorOutput.seekMap(seekMap);
            }
        }, idGenerator);
    }

    @Override
    public void packetStarted(long pesTimeUs, int flags) {
        reader.packetStarted(pesTimeUs, flags);
    }

    @Override
    public void consume(ParsableByteArray data) throws ParserException {
        reader.consume(data);
    }

    @Override
    public void packetFinished() {
        reader.packetFinished();
    }

    @Override
    public void endOfInputReached() {
        reader.endOfInputReached();
    }

    /** Resolves to the real track at the first format (or sample, if a reader skips the format). */
    private static final class Lazy implements TrackOutput {
        private final ExtractorOutput output;
        private final int id;
        private final int type;
        @Nullable private TrackOutput real;

        Lazy(ExtractorOutput output, int id, int type) {
            this.output = output;
            this.id = id;
            this.type = type;
        }

        private TrackOutput real() {
            if (real == null) {
                real = output.track(id, type);
            }
            return real;
        }

        @Override
        public void format(Format format) {
            real().format(format);
        }

        @Override
        public int sampleData(DataReader input, int length, boolean allowEndOfInput, int sampleDataPart)
                throws IOException {
            return real().sampleData(input, length, allowEndOfInput, sampleDataPart);
        }

        @Override
        public void sampleData(ParsableByteArray data, int length, int sampleDataPart) {
            real().sampleData(data, length, sampleDataPart);
        }

        @Override
        public void sampleMetadata(long timeUs, int flags, int size, int offset, @Nullable CryptoData cryptoData) {
            real().sampleMetadata(timeUs, flags, size, offset, cryptoData);
        }
    }
}
