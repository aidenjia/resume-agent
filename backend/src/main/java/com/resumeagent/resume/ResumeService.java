package com.resumeagent.resume;

import com.resumeagent.agent.DeepSeekOcrClient;
import com.resumeagent.casework.CaseSnapshot.ResumeBlock;
import com.resumeagent.casework.CaseSnapshot.ResumeSummary;
import com.resumeagent.casework.CaseStore;
import com.resumeagent.casework.ContentHash;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@DependsOnDatabaseInitialization
public class ResumeService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ResumeService.class);
    private static final Pattern UPLOAD_TEMP = Pattern.compile("upload-[0-9]+\\.tmp");
    private static final Pattern ORIGINAL_FILE =
            Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.(?:docx|pdf)");
    private static final byte[] PDF_HEADER = "%PDF-".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ZIP_HEADER = {'P', 'K', 3, 4};
    private static final int MAX_RESUME_BYTES = 10 * 1024 * 1024;

    private final DeepSeekOcrClient parser;
    private final CaseStore cases;
    private final Path artifactDirectory;

    public ResumeService(
            DeepSeekOcrClient parser,
            CaseStore cases,
            @Value("${resume-agent.data-directory}") Path dataDirectory)
            throws IOException {
        this.parser = parser;
        this.cases = cases;
        this.artifactDirectory =
                Files.createDirectories(dataDirectory.toAbsolutePath().resolve("artifacts"));
        removeInterruptedUploads();
    }

    private void removeInterruptedUploads() throws IOException {
        var registeredIds = new HashSet<>(cases.resumeArtifactIds());
        // The data directory belongs to a single running backend.
        try (var files = Files.newDirectoryStream(artifactDirectory)) {
            for (Path path : files) {
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                String name = path.getFileName().toString();
                if (UPLOAD_TEMP.matcher(name).matches()
                        || (ORIGINAL_FILE.matcher(name).matches()
                                && !registeredIds.contains(name.substring(0, 36)))) {
                    deleteArtifact(path);
                }
            }
        }
    }

    public ResumeSummary upload(String owner, String caseId, String fileName, byte[] bytes)
            throws IOException {
        cases.find(owner, caseId);
        boolean pdf = fileName.toLowerCase(Locale.ROOT).endsWith(".pdf");
        byte[] header = pdf ? PDF_HEADER : ZIP_HEADER;
        if (bytes.length < header.length
                || !Arrays.equals(bytes, 0, header.length, header, 0, header.length)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "文件内容与简历格式不符。");
        }
        var parsed = parser.parse(bytes, pdf);
        String versionId = UUID.randomUUID().toString();
        Path staging = Files.createTempFile(artifactDirectory, "upload-", ".tmp");
        Path artifact = artifactDirectory.resolve(versionId + (pdf ? ".pdf" : ".docx"));
        try {
            Files.write(staging, bytes);
            ResumeSummary summary =
                    new ResumeSummary(
                            versionId,
                            fileName,
                            ContentHash.sha256(bytes),
                            parsed.coverageWarnings());
            List<ResumeBlock> blocks = new ArrayList<>(parsed.pages().size());
            for (var page : parsed.pages()) {
                String blockId = versionId + "-" + page.number();
                blocks.add(
                        new ResumeBlock(
                                blockId, "第 %d 页".formatted(page.number()), page.text(), false));
            }

            Files.move(staging, artifact, StandardCopyOption.ATOMIC_MOVE);
            try {
                cases.addResume(owner, caseId, summary, blocks);
            } catch (RuntimeException failure) {
                deleteArtifact(artifact);
                throw failure;
            }
            return summary;
        } finally {
            deleteArtifact(staging);
        }
    }

    private static void deleteArtifact(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException failure) {
            LOGGER.warn("Unable to remove an unregistered resume file {}", path.getFileName());
        }
    }

    public byte[] readOriginalDocx(ResumeSummary resume) throws IOException {
        if (!resume.fileName().toLowerCase(Locale.ROOT).endsWith(".docx")) {
            throw new ResponseStatusException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, "生成 Word 副本需要 DOCX 简历。");
        }
        return readOriginal(resume);
    }

    public byte[] readOriginal(ResumeSummary resume) throws IOException {
        String name = resume.id() + (isPdf(resume) ? ".pdf" : ".docx");
        if (!ORIGINAL_FILE.matcher(name).matches()) {
            throw new IllegalStateException("Invalid stored resume artifact ID");
        }
        Path artifact = artifactDirectory.resolve(name);
        if (!Files.isRegularFile(artifact, LinkOption.NOFOLLOW_LINKS)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "找不到这份简历的原件，请重新上传。");
        }
        try (var input = Files.newInputStream(artifact, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_RESUME_BYTES + 1);
            if (bytes.length > MAX_RESUME_BYTES
                    || !ContentHash.sha256(bytes).equals(resume.sha256())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "简历原件已变化，请重新上传。");
            }
            return bytes;
        }
    }

    public static boolean isPdf(ResumeSummary resume) {
        return resume.fileName().toLowerCase(Locale.ROOT).endsWith(".pdf");
    }
}
