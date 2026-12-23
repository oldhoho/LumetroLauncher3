package com.pocketeverything.app.parser

import com.pocketeverything.app.search.Tier2Status
import java.io.File
import java.io.InputStream

class ExtractorDispatcher(
    private val txtMdExtractor: DocumentExtractor = TxtMdExtractor(),
    private val docxExtractor: DocumentExtractor = DocxExtractor()
) {
    fun extractByExtension(ext: String, inputStream: InputStream, maxBytes: Long): ExtractionResult {
        return when (ext.lowercase()) {
            "txt", "md", "markdown" -> txtMdExtractor.extract(inputStream, maxBytes)
            "docx" -> docxExtractor.extract(inputStream, maxBytes)
            "pdf" -> ExtractionResult.Failed(
                Tier2Status.SKIPPED_FILTER,
                "PDF 正文解析暂未启用（最小可验版本）"
            )
            "doc" -> ExtractionResult.Failed(
                Tier2Status.UNSUPPORTED_LEGACY_DOC,
                "旧版 .doc 暂不支持正文索引，建议转为 .docx 或 TXT/MD"
            )
            else -> ExtractionResult.Failed(Tier2Status.NOT_APPLICABLE)
        }
    }
}
