package com.kvs.crm.auth.service;

import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import com.kvs.core.exception.BadRequestException;
import com.kvs.core.storage.FileUploads;
import com.kvs.core.storage.StoredFile;
import com.kvs.core.storage.StoredFiles;
import com.kvs.core.storage.UploadPolicy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.UUID;

/**
 * Each user's own profile photo, as School ERP does for staff: the browser crops it to a square JPEG, the file goes to
 * the shared file store (ms-core FileUploads, key {tenant}/staff-photos/{userId}/{uuid}.jpg) and common.users keeps the
 * key. Only the user changes their own photo; anyone signed in to the same tenant can see it.
 */
@Service
public class UserPhotoService {

    public record Photo(byte[] bytes, String contentType) {
    }

    private record Owner(String tenantId, String photoKey) {
    }

    private final JdbcTemplate jdbc;
    private final FileUploads files;
    private final PhotoThumbnails thumbnails;

    public UserPhotoService(JdbcTemplate jdbc, FileUploads files, PhotoThumbnails thumbnails) {
        this.jdbc = jdbc;
        this.files = files;
        this.thumbnails = thumbnails;
    }

    @Transactional
    public void upload(UserRef caller, MultipartFile file) {
        Owner owner = owner(caller.id());
        if (owner == null) {
            throw ApiException.notFound();
        }
        StoredFile stored;
        try {
            stored = files.save(owner.tenantId(), UploadPolicy.STAFF_PHOTO, caller.id(), file);
        } catch (BadRequestException e) {
            // empty, over 5 MB, or not really a JPEG or PNG
            throw ApiException.badRequest("bad_photo", e.getMessage());
        }
        StoredFiles.deleteOnRollback(files.store(), stored.key());
        jdbc.update("UPDATE common.users SET photo_key = ? WHERE id = ?", stored.key(), caller.id());
        if (owner.photoKey() != null) {
            // removed only once the new photo is saved
            StoredFiles.deleteAfterCommit(files.store(), owner.photoKey());
        }
    }

    @Transactional
    public void remove(UserRef caller) {
        Owner owner = owner(caller.id());
        if (owner == null || owner.photoKey() == null) {
            return;
        }
        jdbc.update("UPDATE common.users SET photo_key = NULL WHERE id = ?", caller.id());
        StoredFiles.deleteAfterCommit(files.store(), owner.photoKey());
    }

    /** The photo of a user in the caller's tenant, or with `size` a small JPEG for avatars. 404 when there is none. */
    public Photo read(UserRef caller, UUID userId, Integer size) {
        Owner viewer = owner(caller.id());
        Owner owner = owner(userId);
        if (viewer == null || owner == null || owner.photoKey() == null || !owner.tenantId().equals(viewer.tenantId())) {
            throw ApiException.notFound();
        }
        String key = owner.photoKey();
        if (size != null) {
            byte[] small = thumbnails.thumbnail(key, size, () -> files.store().readAllBytes(key).orElse(null));
            if (small != null) {
                return new Photo(small, "image/jpeg");
            }
        }
        byte[] bytes = files.store().readAllBytes(key).orElseThrow(ApiException::notFound);
        return new Photo(bytes, key.endsWith(".png") ? "image/png" : "image/jpeg");
    }

    private Owner owner(UUID userId) {
        List<Owner> rows = jdbc.query("SELECT tenant_id, photo_key FROM common.users WHERE id = ? AND active",
                (rs, i) -> new Owner(rs.getString(1), rs.getString(2)), userId);
        return rows.isEmpty() ? null : rows.get(0);
    }
}
