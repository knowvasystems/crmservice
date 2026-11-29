package com.kvs.crm.auth.controller;

import com.kvs.crm.auth.service.UserPhotoService;
import com.kvs.crm.auth.service.UserPhotoService.Photo;
import com.kvs.crm.web.CurrentUser;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.security.Principal;
import java.util.UUID;

/** Your own profile photo (upload, remove), and any colleague's photo for avatars */
@RestController
public class UserPhotoController {

    private final UserPhotoService photos;
    private final CurrentUser currentUser;

    public UserPhotoController(UserPhotoService photos, CurrentUser currentUser) {
        this.photos = photos;
        this.currentUser = currentUser;
    }

    @PostMapping(value = "/api/v1/auth/photo", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Void> upload(@RequestParam("file") MultipartFile file, Principal principal) {
        photos.upload(currentUser.require(principal), file);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/api/v1/auth/photo")
    public ResponseEntity<Void> remove(Principal principal) {
        photos.remove(currentUser.require(principal));
        return ResponseEntity.noContent().build();
    }

    /** size=96: a small JPEG for avatars; without it, the photo as uploaded */
    @GetMapping("/api/v1/users/{userId}/photo")
    public ResponseEntity<byte[]> photo(@PathVariable UUID userId, @RequestParam(required = false) Integer size, Principal principal) {
        Photo photo = photos.read(currentUser.require(principal), userId, size);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(photo.contentType()))
                .cacheControl(CacheControl.noCache().cachePrivate())
                .body(photo.bytes());
    }
}
