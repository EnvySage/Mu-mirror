package org.xianshen.mumirrorb.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.xianshen.mumirrorb.common.exception.BusinessException;
import org.xianshen.mumirrorb.vault.DiaryImageAssets;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "MIRROR_TEST_DB_URL", matches = "^jdbc:postgresql:.*$")
class DiaryImageAssetsDatabaseTest {
    private static final UUID OWNER = UUID.randomUUID();
    private static final UUID STRANGER = UUID.randomUUID();
    private static final UUID PROPOSAL = UUID.randomUUID();
    private static final UUID OTHER_PROPOSAL = UUID.randomUUID();
    private static final byte[] IMAGE = {1, 2, 3};

    @Test
    void staleDraftImagesExpireButActiveDraftsAndPreviouslySavedAssetsSurvive() throws Exception {
        try (Connection connection = open()) {
            var db = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            var assets = new DiaryImageAssets(new NamedParameterJdbcTemplate(db));
            seed(db, 1, OWNER);
            seed(db, 2, OWNER);
            seed(db, 3, OWNER);
            seed(db, 4, STRANGER);
            db.update("""
                    INSERT INTO vault_items(id, user_id, original_name, mime, size_bytes, category, digest_status)
                    VALUES (5, ?, 'ordinary.txt', 'text/plain', 3, 'note', 'confirmed')
                    """, OWNER);

            assertNull(assets.thumbnail(STRANGER, 1L));
            assertEquals(4041, assertThrows(BusinessException.class,
                    () -> assets.reserve(OWNER, PROPOSAL, null, List.of(4L))).getCode());
            assertThrows(BusinessException.class,
                    () -> assets.reserve(OWNER, PROPOSAL, null, List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L)));

            assets.reserve(OWNER, PROPOSAL, null, List.of(1L, 2L));
            assertEquals(409, assertThrows(BusinessException.class,
                    () -> assets.reserve(OWNER, OTHER_PROPOSAL, null, List.of(1L))).getCode());
            assertEquals(409, assertThrows(BusinessException.class,
                    () -> assets.deleteUnbound(OWNER, 1L)).getCode());

            assets.reserve(OWNER, PROPOSAL, null, List.of(1L));
            assertNull(assets.thumbnail(OWNER, 2L), "removing a new draft image deletes its thumbnail");
            assertEquals(0, db.queryForObject("SELECT count(*) FROM vault_blobs WHERE vault_item_id=2", Integer.class));
            assets.cleanupExpired();
            assertArrayEquals(IMAGE, assets.thumbnail(OWNER, 1L), "a live proposal outlives 24 hours");
            assertNull(assets.thumbnail(OWNER, 3L), "an unbound upload expires");
            assertEquals(List.of("ordinary.txt"), db.queryForList(
                    "SELECT original_name FROM vault_metadata", String.class));
            var beforeLegacyDelete = connection.setSavepoint();
            db.update("DELETE FROM vault_blobs WHERE vault_item_id=1");
            assertThrows(DataIntegrityViolationException.class,
                    () -> db.update("DELETE FROM vault_items WHERE id=1"));
            connection.rollback(beforeLegacyDelete);

            assets.bind(OWNER, PROPOSAL, 100L, List.of(1L));
            assertEquals(100, db.queryForObject("SELECT diary_record_id FROM vault_items WHERE id=1", Integer.class));
            assertEquals(409, assertThrows(BusinessException.class,
                    () -> assets.bind(OWNER, null, 101L, List.of(1L))).getCode());
            assets.detach(OWNER, 100L);
            assets.cleanupExpired();
            assertArrayEquals(IMAGE, assets.thumbnail(OWNER, 1L), "deleting a saved diary retains image data");
            assertEquals(1, db.queryForObject("SELECT count(*) FROM vault_blobs WHERE vault_item_id=1", Integer.class));
            assertEquals(409, assertThrows(BusinessException.class,
                    () -> assets.bind(OWNER, null, 101L, List.of(1L))).getCode());

            assets.deleteUnbound(OWNER, 1L);
            assertNull(assets.thumbnail(OWNER, 1L));
            assertNotNull(db.queryForObject("SELECT deleted_at::text FROM vault_items WHERE id=1", String.class));
        }
    }

    @Test
    void removingSavedImageFromReviewRetainsItUntilConfirmation() throws Exception {
        try (Connection connection = open()) {
            var db = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            var assets = new DiaryImageAssets(new NamedParameterJdbcTemplate(db));
            seed(db, 1, OWNER);
            seed(db, 2, OWNER);
            assets.bind(OWNER, null, 100L, List.of(1L));
            assets.reserve(OWNER, PROPOSAL, 100L, List.of(1L, 2L));
            assets.reserve(OWNER, PROPOSAL, 100L, List.of(2L));
            assertEquals(100, db.queryForObject("SELECT diary_record_id FROM vault_items WHERE id=1", Integer.class));
            assets.discard(OWNER, PROPOSAL);
            assertArrayEquals(IMAGE, assets.thumbnail(OWNER, 1L));
            assertNull(assets.thumbnail(OWNER, 2L));

            assets.bind(OWNER, null, 100L, List.of());
            assertNull(db.queryForObject("SELECT diary_record_id FROM vault_items WHERE id=1", Long.class));
            assertArrayEquals(IMAGE, assets.thumbnail(OWNER, 1L));
        }
    }

    private static Connection open() throws Exception {
        Connection connection = DriverManager.getConnection(System.getenv("MIRROR_TEST_DB_URL"),
                System.getenv().getOrDefault("MIRROR_TEST_DB_USERNAME", "postgres"),
                System.getenv().getOrDefault("MIRROR_TEST_DB_PASSWORD", ""));
        try {
            connection.setAutoCommit(false);
            try (var statement = connection.createStatement()) {
                String schema = "test_diary_vault_" + UUID.randomUUID().toString().replace("-", "");
                String views = schema + "_ai";
                statement.execute("CREATE SCHEMA " + schema + "; CREATE SCHEMA " + views
                        + "; SET LOCAL search_path TO " + schema + ", public");
                statement.execute("""
                        CREATE TABLE records (id bigint PRIMARY KEY, user_id uuid NOT NULL);
                        CREATE TABLE assistant_actions (id uuid PRIMARY KEY, user_id uuid NOT NULL, state text);
                        CREATE TABLE vault_items (
                          id bigint PRIMARY KEY, user_id uuid NOT NULL, original_name text, mime text,
                          size_bytes bigint NOT NULL, category text, description text, digest_status text NOT NULL,
                          payment_receipt boolean NOT NULL DEFAULT false, source_chunk_id bigint,
                          created_at timestamptz DEFAULT now(), deleted_at timestamptz
                        );
                        CREATE TABLE vault_blobs (vault_item_id bigint PRIMARY KEY REFERENCES vault_items, data bytea);
                        """);
                String migration = Files.readString(Path.of("src/main/resources/db/migration-v27-diary-images.sql"))
                        .replace("mirror_ai.", views + ".");
                statement.execute(migration);
                statement.execute(migration);
                // The view alias is scoped to this transaction's temporary schema via this test connection.
                statement.execute("CREATE VIEW vault_metadata AS SELECT * FROM " + views + ".vault_metadata");
            }
            var db = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            db.update("INSERT INTO records(id, user_id) VALUES (100, ?), (101, ?)", OWNER, OWNER);
            db.update("INSERT INTO assistant_actions(id, user_id, state) VALUES (?, ?, 'PENDING'), (?, ?, 'PENDING')",
                    PROPOSAL, OWNER, OTHER_PROPOSAL, OWNER);
            return connection;
        } catch (Exception error) {
            connection.close();
            throw error;
        }
    }

    private static void seed(JdbcTemplate db, long id, UUID owner) {
        db.update("""
                INSERT INTO vault_items(id, user_id, original_name, mime, size_bytes, category, digest_status, created_at)
                VALUES (?, ?, 'picture.webp', 'image/webp', 3, 'diary', 'skipped', now() - interval '25 hours')
                """, id, owner);
        db.update("INSERT INTO vault_blobs (vault_item_id, data) VALUES (?, ?)", id, IMAGE);
        db.update("INSERT INTO vault_thumbnails (vault_item_id, data) VALUES (?, ?)", id, IMAGE);
    }
}
