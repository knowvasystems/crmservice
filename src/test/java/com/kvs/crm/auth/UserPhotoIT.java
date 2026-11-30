package com.kvs.crm.auth;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.UserAdminService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.auth.service.UserPhotoService;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.MANAGER;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Profile photos. Only users this test creates (new-photo-*) get a photo, so the seeded accounts stay as they are. */
@SpringBootTest
@ActiveProfiles("test")
class UserPhotoIT {

    static final UserRef MANAGER_USER = new UserRef(MANAGER, "MANAGER");
    static final String PASSWORD = "a-new-password-1";

    @Autowired UserAdminService users;
    @Autowired UserPhotoService photos;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    @AfterEach
    void removeTestUsers() {
        jdbc.update("DELETE FROM acmedata.user_branch WHERE user_id IN (SELECT id FROM common.users WHERE email LIKE 'new-photo-%@acme.example.test')");
        jdbc.update("DELETE FROM acmedata.rep_profile WHERE user_id IN (SELECT id FROM common.users WHERE email LIKE 'new-photo-%@acme.example.test')");
        jdbc.update("DELETE FROM common.users WHERE email LIKE 'new-photo-%@acme.example.test'");
    }

    private UserRef newRep(String email) {
        UUID id = TenantContext.callAs(TENANT, () -> users.addUser(MANAGER_USER, "Photo Rep", email, null, "REP", 20, 5, "1.00", null).userId());
        return new UserRef(id, "REP");
    }

    private static byte[] jpeg(int w, int h) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB), "jpg", out);
        return out.toByteArray();
    }

    @Test
    void aRepUploadsTheirPhotoAndAColleagueSeesASmallCopy() throws Exception {
        var added = TenantContext.callAs(TENANT, () -> users.addUser(MANAGER_USER, "Photo Rep", "new-photo-1@acme.example.test", null, "REP", 20, 5, "1.00", null));
        UserRef rep = new UserRef(added.userId(), "REP");
        assertThat(auth.login("new-photo-1@acme.example.test", added.temporaryPassword()).user()).containsEntry("photo", false);

        photos.upload(rep, new MockMultipartFile("file", "me.jpg", "image/jpeg", jpeg(512, 512)));

        assertThat(auth.me(rep)).containsEntry("photo", true);
        var small = photos.read(MANAGER_USER, rep.id(), 96);
        assertThat(small.contentType()).isEqualTo("image/jpeg");
        BufferedImage img = ImageIO.read(new ByteArrayInputStream(small.bytes()));
        assertThat(img.getWidth()).isEqualTo(96);
        assertThat(photos.read(rep, rep.id(), null).bytes().length).isGreaterThan(0);
    }

    @Test
    void aNewPhotoReplacesTheOldFileAndRemovingClearsIt() throws Exception {
        UserRef rep = newRep("new-photo-2@acme.example.test");
        photos.upload(rep, new MockMultipartFile("file", "a.jpg", "image/jpeg", jpeg(64, 64)));
        String first = jdbc.queryForObject("SELECT photo_key FROM common.users WHERE id = ?", String.class, rep.id());

        photos.upload(rep, new MockMultipartFile("file", "b.jpg", "image/jpeg", jpeg(80, 80)));
        String second = jdbc.queryForObject("SELECT photo_key FROM common.users WHERE id = ?", String.class, rep.id());
        assertThat(second).isNotEqualTo(first).startsWith(TENANT + "/staff-photos/" + rep.id());

        photos.remove(rep);
        assertThatThrownBy(() -> photos.read(MANAGER_USER, rep.id(), 96))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("not_found");
    }

    @Test
    void aFileThatIsNotAnImageIsRefused() {
        UserRef rep = newRep("new-photo-3@acme.example.test");
        assertThatThrownBy(() -> photos.upload(rep, new MockMultipartFile("file", "x.jpg", "image/jpeg", "not an image".getBytes())))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("bad_photo");
    }
}
