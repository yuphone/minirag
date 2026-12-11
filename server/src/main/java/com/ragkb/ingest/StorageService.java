package com.ragkb.ingest;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.HexFormat;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/**
 * 落盘与哈希。
 *
 * 关键约束：**不把文件整读进内存**——用流复制，边写边算 SHA-256；
 * 大文件也不会把堆打爆（2C2G 上尤其重要）。
 */
@Service
public class StorageService {

    /** 落盘目录；生产由配置指向持久盘，测试指向 target 下的临时目录。 */
    private final Path root;

    public StorageService(@Value("${ragkb.storage.dir:./data/uploads}") String dir) {
        this.root = Path.of(dir).toAbsolutePath().normalize();
    }

    /**
     * 把上传内容流式写入目标路径，同时计算 SHA-256。
     *
     * @param file 上传文件
     * @param docId 目标文档 id（文件名用它，避免用户文件名带来的路径问题）
     * @param ext 扩展名（含点，如 .md；未知传空串）
     * @return 落盘绝对路径与十六进制哈希
     */
    public Saved save(MultipartFile file, String docId, String ext) throws IOException {
        Files.createDirectories(root);
        Path target = root.resolve(docId + ext);
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
        try (InputStream in = file.getInputStream();
             DigestInputStream digest = new DigestInputStream(in, md)) {
            Files.copy(digest, target, StandardCopyOption.REPLACE_EXISTING);
        }
        return new Saved(target, HexFormat.of().formatHex(md.digest()));
    }

    /** 删除文件；不存在视为成功（幂等）。 */
    public void delete(String path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(Path.of(path));
        } catch (IOException ignored) {
            // 文件删除失败不回滚业务：留孤儿文件可后续清理，审计里会记录
        }
    }

    /** 读取文本内容（仅 txt/md 阶段使用；解析器接入后由解析层替代）。 */
    public String readText(String path) throws IOException {
        return Files.readString(Path.of(path));
    }

    /** 存储根目录；清理任务需要它扫描孤儿文件。 */
    public Path root() {
        return root;
    }

    /** 落盘结果：路径与内容哈希。 */
    public record Saved(Path path, String sha256) {}
}
