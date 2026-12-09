package com.resumeagent.resume;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackageRelationship;
import org.apache.poi.openxml4j.opc.TargetMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ResumePreviewService {
    private static final Logger LOGGER = LoggerFactory.getLogger(ResumePreviewService.class);
    private static final int MAX_PREVIEW_BYTES = 20 * 1024 * 1024;
    private final Semaphore renderSlot = new Semaphore(1);
    private final String soffice;

    public ResumePreviewService(@Value("${RESUME_AGENT_SOFFICE:}") String soffice) {
        this.soffice = soffice.strip();
    }

    public byte[] renderDocx(byte[] original) {
        if (!renderSlot.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "正在生成另一份版式预览，请稍后重试。");
        }
        Path work = null;
        Process render = null;
        try {
            checkDocumentLinks(original);
            work = Files.createTempDirectory("resume-preview-");
            Path input = work.resolve("resume.docx");
            Path output = work.resolve("resume.pdf");
            Files.write(input, original);
            var command =
                    new ProcessBuilder(renderCommand(work, input))
                            .directory(work.toFile())
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                            .redirectError(ProcessBuilder.Redirect.DISCARD);
            command.environment().keySet().removeIf(key -> key.startsWith("RESUME_AGENT_"));
            command.environment().put("RESUME_PREVIEW_INPUT", input.toString());
            command.environment().put("RESUME_PREVIEW_OUTPUT", output.toString());
            render = command.start();
            if (!render.waitFor(20, TimeUnit.SECONDS)) {
                throw new ResponseStatusException(
                        HttpStatus.GATEWAY_TIMEOUT, "生成版式预览超时，可以继续查看识别文本。");
            }
            if (render.exitValue() != 0 || !Files.isRegularFile(output)) {
                throw renderUnavailable();
            }
            try (var stream = Files.newInputStream(output)) {
                byte[] bytes = stream.readNBytes(MAX_PREVIEW_BYTES + 1);
                if (bytes.length > MAX_PREVIEW_BYTES
                        || bytes.length < 5
                        || !new String(bytes, 0, 5, StandardCharsets.US_ASCII).equals("%PDF-")) {
                    throw renderUnavailable();
                }
                return bytes;
            }
        } catch (IOException failed) {
            throw renderUnavailable();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw renderUnavailable();
        } finally {
            if (render != null && render.isAlive()) {
                render.descendants().forEach(ProcessHandle::destroyForcibly);
                render.destroyForcibly();
            }
            cleanup(work);
            renderSlot.release();
        }
    }

    private List<String> renderCommand(Path work, Path input) throws IOException {
        boolean windows =
                System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows");
        if (soffice.isEmpty() && windows) {
            try (var source = new ClassPathResource("word-preview.ps1").getInputStream()) {
                return List.of(
                        "powershell.exe",
                        "-NoLogo",
                        "-NoProfile",
                        "-NonInteractive",
                        "-Command",
                        new String(source.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return List.of(
                soffice.isEmpty() ? "soffice" : soffice,
                "-env:UserInstallation=" + work.resolve("profile").toUri(),
                "--headless",
                "--convert-to",
                "pdf:writer_pdf_Export",
                "--outdir",
                work.toString(),
                input.toString());
    }

    private static void checkDocumentLinks(byte[] original) {
        try (var document = OPCPackage.open(new ByteArrayInputStream(original))) {
            for (var relationship : document.getRelationships()) {
                checkRelationship(relationship);
            }
            for (var part : document.getParts()) {
                if (part.isRelationshipPart()) continue;
                for (var relationship : part.getRelationships()) {
                    checkRelationship(relationship);
                }
            }
        } catch (ResponseStatusException rejected) {
            throw rejected;
        } catch (Exception failed) {
            throw renderUnavailable();
        }
    }

    private static void checkRelationship(PackageRelationship relationship) {
        if (relationship.getTargetMode() == TargetMode.EXTERNAL
                && !relationship.getRelationshipType().endsWith("/hyperlink")) {
            throw new ResponseStatusException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "简历含外部引用，可以下载原件或查看识别文本。");
        }
    }

    private static ResponseStatusException renderUnavailable() {
        return new ResponseStatusException(
                HttpStatus.UNPROCESSABLE_ENTITY, "暂时无法生成 Word 版式预览，可以下载原件或查看识别文本。");
    }

    private static void cleanup(Path work) {
        if (work == null) return;
        try (var files = Files.walk(work)) {
            for (Path path : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException failed) {
            LOGGER.warn("Unable to clean up a temporary resume preview");
        }
    }
}
