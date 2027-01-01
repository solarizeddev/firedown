package com.solarized.firedown;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.drawable.PictureDrawable;
import android.os.ParcelFileDescriptor;

import androidx.annotation.NonNull;

import com.bumptech.glide.Glide;
import com.bumptech.glide.GlideBuilder;
import com.bumptech.glide.Registry;
import com.bumptech.glide.load.model.GlideUrl;
import com.bumptech.glide.module.AppGlideModule;
import com.caverock.androidsvg.SVG;
import com.solarized.firedown.glide.ApkIconDecoder;
import com.solarized.firedown.glide.GeckoImageFallback;
import com.solarized.firedown.glide.DataUriModelLoader;
import com.solarized.firedown.glide.DownloadEntityModelLoaderFactory;
import com.solarized.firedown.glide.MediaFile;
import com.solarized.firedown.glide.MediaFileModelLoader;
import com.solarized.firedown.glide.FaviconModel;
import com.solarized.firedown.glide.FaviconModelLoader;
import com.solarized.firedown.glide.AudioArtDecoder;
import com.solarized.firedown.data.FaviconStore;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.glide.VideoFrameDecoder;
import com.solarized.firedown.glide.VaultObjectModel;
import com.solarized.firedown.glide.VaultThumbModel;
import com.solarized.firedown.glide.VaultObjectModelLoader;
import com.solarized.firedown.glide.VaultThumbModelLoader;
import com.solarized.firedown.glide.svg.SVGEncoder;
import com.solarized.firedown.glide.svg.SvgDecoder;
import com.solarized.firedown.glide.svg.SvgDrawableTranscoder;

import java.io.InputStream;
import java.nio.ByteBuffer;

import dagger.hilt.EntryPoint;
import dagger.hilt.InstallIn;
import dagger.hilt.android.EntryPointAccessors;
import dagger.hilt.components.SingletonComponent;
import okhttp3.OkHttpClient;

@com.bumptech.glide.annotation.GlideModule
public class GlideModule extends AppGlideModule {

    // 1. Define an EntryPoint to bridge Hilt and Glide
    @EntryPoint
    @InstallIn(SingletonComponent.class)
    interface GlideInterceptor {
        OkHttpClient getOkHttpClient();

        FaviconStore getFaviconStore();
    }

    @Override
    public boolean isManifestParsingEnabled() {
        return false;
    }

    @Override
    public void applyOptions(@NonNull Context context, @NonNull GlideBuilder builder) {
        super.applyOptions(context, builder);
    }
    @Override
    public void registerComponents(@NonNull Context context, @NonNull Glide glide, Registry registry) {

        GlideInterceptor entryPoint = EntryPointAccessors.fromApplication(
                context.getApplicationContext(),
                GlideInterceptor.class
        );

        OkHttpClient client = entryPoint.getOkHttpClient();

        registry.register(SVG.class, PictureDrawable.class, new SvgDrawableTranscoder());
        registry.replace(GlideUrl.class, InputStream.class, new OkHttpUrlLoader.Factory(client));
        registry.append(DownloadEntity.class, ParcelFileDescriptor.class, new DownloadEntityModelLoaderFactory(context));
        // Video and audio downloads are a MediaFile, read only by the two
        // decoders below: a ParcelFileDescriptor would also go through Glide's
        // own video decoder after ours failed (twice: the Bitmap and the
        // BitmapDrawable decode paths), and a file that crashes the phone's
        // media service crashes it on every open.
        registry.append(DownloadEntity.class, MediaFile.class, new MediaFileModelLoader.Factory(context));
        // Backed-up objects in the backup FOLDER → decrypt-on-read InputStream,
        // so a preview can be shown from the encrypted file (Backups list /
        // stream viewer) even after the local copy is deleted. Built-in stream
        // decoders take it from there (images); the DEK is unwrapped on-device
        // by the loader.
        registry.append(VaultObjectModel.class, InputStream.class,
                new VaultObjectModelLoader.Factory(context));
        // The STORED sidecar preview (base64 JPEG). Registered so the Backups
        // list renders it through Glide — its memory cache and bitmap pool —
        // instead of decoding base64+JPEG on the main thread into a hand-rolled
        // LruCache. Keyed by the server-random objectId; callers must pass
        // DiskCacheStrategy.NONE (see the loader's class doc).
        registry.append(VaultThumbModel.class, InputStream.class,
                new VaultThumbModelLoader.Factory());
        // Page favicons from Firedown's own favicon store (FaviconStore): the
        // stored bytes, or one fetch to fill a gap. Callers pass
        // DiskCacheStrategy.NONE — the store is the disk cache.
        registry.append(FaviconModel.class, InputStream.class,
                new FaviconModelLoader.Factory(entryPoint.getFaviconStore(), client));
        // A video download's frame (another one when it is blank: FlatFrame,
        // FrameSearch) and an audio download's embedded cover art. A frame
        // the phone cannot decode leaves the type's glyph: there is no
        // second decoder.
        registry.append(MediaFile.class, Bitmap.class, new VideoFrameDecoder(glide.getBitmapPool(), context.getCacheDir()));
        registry.append(MediaFile.class, Bitmap.class, new AudioArtDecoder(glide.getBitmapPool()));
        registry.append(ParcelFileDescriptor.class, Bitmap.class, new PdfDecoder(glide.getBitmapPool()));
        registry.prepend(Registry.BUCKET_BITMAP, InputStream.class, Bitmap.class, new ApkIconDecoder(context, glide.getBitmapPool()));
        // JPEG XL and the AVIF Android cannot read (before 12; 4:4:4 and
        // animated ones on 12): Gecko's own decoder, from the bytes already
        // fetched, appended so Android's decoder answers first. See
        // GeckoImageFallback.
        registry.append(Registry.BUCKET_BITMAP, InputStream.class, Bitmap.class,
                new GeckoImageFallback.StreamDecoder(glide.getBitmapPool(), false));
        registry.append(Registry.BUCKET_BITMAP, ByteBuffer.class, Bitmap.class,
                new GeckoImageFallback.ByteBufferDecoder(glide.getBitmapPool(), false));
        registry.append(Registry.BUCKET_BITMAP, ParcelFileDescriptor.class, Bitmap.class,
                new GeckoImageFallback.FileDecoder(glide.getBitmapPool(), false));
        // The AVIF Android only refuses after most of a second: Gecko first.
        registry.prepend(Registry.BUCKET_BITMAP, InputStream.class, Bitmap.class,
                new GeckoImageFallback.StreamDecoder(glide.getBitmapPool(), true));
        registry.prepend(Registry.BUCKET_BITMAP, ByteBuffer.class, Bitmap.class,
                new GeckoImageFallback.ByteBufferDecoder(glide.getBitmapPool(), true));
        registry.prepend(Registry.BUCKET_BITMAP, ParcelFileDescriptor.class, Bitmap.class,
                new GeckoImageFallback.FileDecoder(glide.getBitmapPool(), true));
        registry.append(SVG.class, new SVGEncoder(glide.getArrayPool(), glide.getBitmapPool()));
        registry.append(InputStream.class, SVG.class, new SvgDecoder());
        registry.prepend(String.class, InputStream.class, new DataUriModelLoader.Factory());
    }
}
