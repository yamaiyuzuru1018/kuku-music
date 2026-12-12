package demo;

import java.net.URI;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@SpringBootApplication
@RestController
@RequestMapping("/api")
public class KukuApplication {
    private static final Map<String, List<String>> FIELDS = Map.of(
        "categories", List.of("name"), "artists", List.of("name", "bio"),
        "albums", List.of("artist_id", "title", "released_on"),
        "songs", List.of("category_id", "album_id", "title", "audio_url"),
        "playlists", List.of("title", "owner", "description")
    );
    private static final String SONGS = """
        SELECT s.*, c.name AS category_name, a.title AS album_title, r.name AS artist_name
        FROM songs s JOIN categories c ON c.id=s.category_id
        JOIN albums a ON a.id=s.album_id JOIN artists r ON r.id=a.artist_id
        """;
    private final JdbcTemplate db;

    public KukuApplication(JdbcTemplate db) { this.db = db; }
    public static void main(String[] args) { SpringApplication.run(KukuApplication.class, args); }

    @GetMapping("/{module}")
    public List<Map<String, Object>> list(@PathVariable String module) {
        fields(module);
        if (module.equals("songs")) return db.queryForList(SONGS + " ORDER BY s.id DESC");
        return db.queryForList("SELECT * FROM " + module + " ORDER BY id DESC");
    }

    @PostMapping("/{module}")
    @ResponseStatus(HttpStatus.CREATED)
    public void create(@PathVariable String module, @RequestBody Map<String, Object> input) {
        var columns = fields(module);
        String marks = String.join(",", Collections.nCopies(columns.size(), "?"));
        db.update("INSERT INTO " + module + " (" + String.join(",", columns) + ") VALUES (" + marks + ")",
            values(columns, input).toArray());
    }

    @PutMapping("/{module}/{id}")
    public void edit(@PathVariable String module, @PathVariable long id, @RequestBody Map<String, Object> input) {
        var columns = fields(module);
        var args = values(columns, input);
        args.add(id);
        String assignments = String.join(",", columns.stream().map(column -> column + "=?").toList());
        affected(db.update("UPDATE " + module + " SET " + assignments + " WHERE id=?", args.toArray()));
    }

    @DeleteMapping("/{module}/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove(@PathVariable String module, @PathVariable long id) {
        fields(module);
        affected(db.update("DELETE FROM " + module + " WHERE id=?", id));
    }

    @GetMapping("/charts")
    public List<Map<String, Object>> charts() {
        return db.queryForList(SONGS + " WHERE s.plays>0 ORDER BY s.plays DESC, s.id DESC LIMIT 20");
    }

    @PostMapping("/songs/{id}/play")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void played(@PathVariable long id) {
        affected(db.update("UPDATE songs SET plays=plays+1 WHERE id=?", id));
    }

    @GetMapping("/playlists/{id}/songs")
    public List<Map<String, Object>> playlistSongs(@PathVariable long id) {
        exists("playlists", id);
        return db.queryForList(SONGS + " JOIN playlist_songs p ON p.song_id=s.id WHERE p.playlist_id=? ORDER BY p.id", id);
    }

    record Track(long songId) {}

    @PostMapping("/playlists/{id}/songs")
    @ResponseStatus(HttpStatus.CREATED)
    public void addTrack(@PathVariable long id, @RequestBody Track track) {
        db.update("INSERT INTO playlist_songs (playlist_id,song_id) VALUES (?,?)", id, track.songId());
    }

    @DeleteMapping("/playlists/{id}/songs/{song}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeTrack(@PathVariable long id, @PathVariable long song) {
        affected(db.update("DELETE FROM playlist_songs WHERE playlist_id=? AND song_id=?", id, song));
    }

    @GetMapping("/favorites")
    public List<Map<String, Object>> favorites(@RequestParam String listener) {
        return db.queryForList(SONGS + " JOIN favorites f ON f.song_id=s.id WHERE f.listener=? ORDER BY s.id DESC",
            required(listener, "昵称", 80));
    }

    @PutMapping("/songs/{id}/favorite")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void favorite(@PathVariable long id, @RequestParam String listener, @RequestParam boolean saved) {
        String name = required(listener, "昵称", 80);
        exists("songs", id);
        if (saved) {
            try {
                db.update("INSERT INTO favorites (song_id,listener) VALUES (?,?)", id, name);
            } catch (DuplicateKeyException ignored) {
                // The desired favorite already exists.
            }
        } else {
            db.update("DELETE FROM favorites WHERE song_id=? AND listener=?", id, name);
        }
    }

    @GetMapping("/songs/{id}/comments")
    public List<Map<String, Object>> comments(@PathVariable long id) {
        exists("songs", id);
        return db.queryForList("SELECT * FROM comments WHERE song_id=? ORDER BY id", id);
    }

    record Comment(String listener, String content) {}

    @PostMapping("/songs/{id}/comments")
    @ResponseStatus(HttpStatus.CREATED)
    public void comment(@PathVariable long id, @RequestBody Comment comment) {
        db.update("INSERT INTO comments (song_id,listener,content) VALUES (?,?,?)", id,
            required(comment.listener(), "昵称", 80), required(comment.content(), "评论", 500));
    }

    private List<String> fields(String module) {
        var result = FIELDS.get(module);
        if (result == null) throw error(HttpStatus.NOT_FOUND, "模块不存在");
        return result;
    }

    private ArrayList<Object> values(List<String> columns, Map<String, Object> input) {
        var result = new ArrayList<Object>();
        for (String column : columns) {
            Object value = input.get(column);
            result.add(switch (column) {
                case "category_id", "album_id", "artist_id" -> positiveId(value);
                case "released_on" -> date(value);
                case "audio_url" -> audio(value);
                case "title" -> required(value, "标题", 150);
                case "name" -> required(value, "名称", 120);
                case "owner" -> required(value, "昵称", 80);
                default -> required(value, "说明", 1000);
            });
        }
        return result;
    }

    private long positiveId(Object value) {
        try {
            long id = Long.parseLong(String.valueOf(value));
            if (id > 0) return id;
        } catch (NumberFormatException ignored) {}
        throw error(HttpStatus.BAD_REQUEST, "请选择有效的关联记录");
    }

    private LocalDate date(Object value) {
        try {
            LocalDate date = LocalDate.parse(String.valueOf(value));
            if (date.getYear() >= 1000 && date.getYear() <= 9999) return date;
        } catch (DateTimeParseException ignored) {}
        throw error(HttpStatus.BAD_REQUEST, "发行日期无效");
    }

    private String audio(Object value) {
        String url = required(value, "音频地址", 1000);
        if (url.equals("/demo.wav")) return url;
        try {
            URI uri = URI.create(url);
            if (("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                && uri.getHost() != null && uri.getUserInfo() == null) return url;
        } catch (IllegalArgumentException ignored) {}
        throw error(HttpStatus.BAD_REQUEST, "请输入 HTTP 或 HTTPS 音频直链，或使用 /demo.wav");
    }

    private String required(Object value, String label, int limit) {
        if (value instanceof String text && !text.isBlank() && text.strip().length() <= limit) return text.strip();
        throw error(HttpStatus.BAD_REQUEST, label + "长度应在 1 到 " + limit + " 之间");
    }

    private void exists(String table, long id) {
        if (db.queryForList("SELECT id FROM " + table + " WHERE id=?", id).isEmpty()) affected(0);
    }

    private void affected(int count) {
        if (count == 0) throw error(HttpStatus.NOT_FOUND, "记录不存在");
    }

    private ResponseStatusException error(HttpStatus status, String reason) { return new ResponseStatusException(status, reason); }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> problem(ResponseStatusException failure) {
        return ResponseEntity.status(failure.getStatusCode()).body(Map.of("error", failure.getReason()));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    Map<String, String> conflict() { return Map.of("error", "名称或歌曲重复、关联记录不存在，或记录仍被引用"); }
}
