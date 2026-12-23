package dev.mirutime.app.pdf;

import android.os.ParcelFileDescriptor;

// Only file descriptors cross this boundary: the isolated renderer never learns
// a path, and the app process never loads android.graphics.pdf or PDFBox.
interface IPdfRenderService {
    // Page count, or -1 when the document cannot be opened.
    int pageCount(in ParcelFileDescriptor pdf);

    // Renders one page into dst as JPEG; a failed render leaves dst empty.
    boolean renderPage(in ParcelFileDescriptor pdf, int pageIndex, int maxWidthPx, in ParcelFileDescriptor dst);

    // Extracts only the PDF text layer for one page as UTF-8. Empty output means
    // that the page has no extractable text; OCR is deliberately a separate step.
    boolean extractPageText(in ParcelFileDescriptor pdf, int pageIndex, in ParcelFileDescriptor dst);

    // Extracts ordered text lines and their page-relative bounding boxes as UTF-8 JSON.
    boolean extractPageTextLayout(in ParcelFileDescriptor pdf, int pageIndex, in ParcelFileDescriptor dst);

    // Extracts page image placements and PNG assets into a ZIP archive. The manifest stores page-relative bounds.
    boolean extractPageImages(in ParcelFileDescriptor pdf, int pageIndex, in ParcelFileDescriptor dst);

    // Writes translated text overlays into a copy of the original PDF. Overlay JSON is UTF-8.
    boolean exportTranslatedPdf(in ParcelFileDescriptor pdf, in ParcelFileDescriptor overlays, in ParcelFileDescriptor dst);
}
