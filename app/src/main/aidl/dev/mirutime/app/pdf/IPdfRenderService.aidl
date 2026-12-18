package dev.mirutime.app.pdf;

import android.os.ParcelFileDescriptor;

// Only file descriptors cross this boundary: the isolated renderer never learns
// a path, and the app process never loads android.graphics.pdf or PDFBox.
interface IPdfRenderService {
    // Page count, or -1 when the document cannot be opened.
    int pageCount(in ParcelFileDescriptor pdf);

    // Renders one page into dst as JPEG; a failed render leaves dst empty.
    void renderPage(in ParcelFileDescriptor pdf, int pageIndex, int maxWidthPx, in ParcelFileDescriptor dst);

    // Extracts embedded raster images used by a page into a ZIP archive. Entries are image files.
    void extractPageImages(in ParcelFileDescriptor pdf, int pageIndex, in ParcelFileDescriptor dst);

    // Extracts only the PDF text layer for one page as UTF-8. Empty output means
    // that the page has no extractable text; OCR is deliberately a separate step.
    void extractPageText(in ParcelFileDescriptor pdf, int pageIndex, in ParcelFileDescriptor dst);

    // Extracts ordered text lines and their page-relative bounding boxes as UTF-8 JSON.
    void extractPageTextLayout(in ParcelFileDescriptor pdf, int pageIndex, in ParcelFileDescriptor dst);

    // Writes translated text overlays into a copy of the original PDF. Overlay JSON is UTF-8.
    void exportTranslatedPdf(in ParcelFileDescriptor pdf, in ParcelFileDescriptor overlays, in ParcelFileDescriptor dst);
}
