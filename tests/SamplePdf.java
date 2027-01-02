package qa.runtime;

import java.util.*;
import static java.nio.charset.StandardCharsets.US_ASCII;

/** Fixed ASCII-only fixture, no disk access and no user-controlled text. */
final class SamplePdf {
    static final String LABEL="SYNTHETIC SAMPLE 01 - LABEL BLUE";
    static byte[] render() { return render(LABEL); }
    static byte[] render(String label) {
        String content="BT /F1 16 Tf 48 710 Td ("+label+") Tj ET\n";
        var parts=List.of("<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
            "<< /Length "+content.length()+" >>\nstream\n"+content+"endstream");
        var doc=new StringBuilder("%PDF-1.4\n");
        var index=new StringBuilder("xref\n0 6\n0000000000 65535 f \n");
        for (int i=0;i<parts.size();i++) {
            index.append(String.format(Locale.ROOT,"%010d 00000 n \n",doc.length()));
            doc.append(i+1).append(" 0 obj\n").append(parts.get(i)).append("\nendobj\n");
        }
        int offset=doc.length();
        return doc.append(index).append("trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n")
            .append(offset).append("\n%%EOF\n").toString().getBytes(US_ASCII);
    }
}
