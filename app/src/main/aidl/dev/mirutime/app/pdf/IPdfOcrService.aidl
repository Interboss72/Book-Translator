package dev.mirutime.app.pdf;
import android.os.ParcelFileDescriptor;
interface IPdfOcrService {
    boolean recognize(in ParcelFileDescriptor image, in ParcelFileDescriptor result, String languages);
}
