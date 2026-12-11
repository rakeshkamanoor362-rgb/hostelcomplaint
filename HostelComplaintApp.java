///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 17
//DEPS org.springframework.boot:spring-boot-starter-web:3.2.5

package com.hostel.complaints;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Hostel Complaint Management System - single file.
 * Run with:  jbang HostelComplaintApp.java
 * Then open: http://localhost:8080
 *
 * Warden login (defaults can be changed with environment variables):
 *   WARDEN_USERNAME (default: warden)
 *   WARDEN_PASSWORD (default: warden123)
 */
@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)
@RestController
public class HostelComplaintApp {

    public static void main(String[] args) {
        SpringApplication.run(HostelComplaintApp.class, args);
    }

    // ---------- Domain ----------

    public static class Complaint {
        public long id;
        public String studentName;
        public String roomNumber;
        public String category;
        public String priority;
        public String description;
        public String status;
        public String adminRemarks;
        public String createdAt;
        public String updatedAt;
    }

    /** Safe view of a complaint for the public feed: no name or room number. */
    public static class PublicComplaint {
        public long id;
        public String category;
        public String priority;
        public String description;
        public String status;
        public String createdAt;
        public String updatedAt;
    }

    static final List<String> CATEGORIES = List.of(
            "ELECTRICAL", "PLUMBING", "CLEANLINESS", "FOOD", "INTERNET", "SECURITY", "FURNITURE", "OTHER");
    static final List<String> PRIORITIES = List.of("LOW", "MEDIUM", "HIGH");
    static final List<String> STATUSES = List.of("OPEN", "IN_PROGRESS", "RESOLVED");

    // In-memory storage (data resets on restart)
    static final Map<Long, Complaint> STORE = new ConcurrentHashMap<>();
    static final AtomicLong SEQUENCE = new AtomicLong(0);

    // ---------- Warden authentication ----------

    static final String WARDEN_USERNAME = env("WARDEN_USERNAME", "warden");
    static final String WARDEN_PASSWORD = env("WARDEN_PASSWORD", "warden123");
    static final long SESSION_TTL_MS = 8L * 60 * 60 * 1000; // 8 hours
    static final Map<String, Long> SESSIONS = new ConcurrentHashMap<>(); // token -> expiry time

    static String env(String key, String fallback) {
        String value = System.getenv(key);
        return (value == null || value.isBlank()) ? fallback : value;
    }

    // ---------- Frontend ----------

    @GetMapping(value = "/", produces = MediaType.TEXT_HTML_VALUE)
    public String index() {
        return PAGE;
    }

    // ---------- Auth API ----------

    @PostMapping("/api/login")
    public ResponseEntity<?> login(@RequestBody Map<String, String> body) {
        String username = text(body, "username");
        String password = text(body, "password");

        boolean valid = safeEquals(username, WARDEN_USERNAME) & safeEquals(password, WARDEN_PASSWORD);
        if (!valid) {
            pauseBriefly(); // slows down password guessing
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("message", "Incorrect username or password."));
        }

        String token = UUID.randomUUID().toString() + UUID.randomUUID().toString().replace("-", "");
        SESSIONS.put(token, System.currentTimeMillis() + SESSION_TTL_MS);
        return ResponseEntity.ok(Map.of("token", token));
    }

    @PostMapping("/api/logout")
    public ResponseEntity<Void> logout(@RequestHeader(value = "Authorization", required = false) String auth) {
        if (auth != null && auth.startsWith("Bearer ")) {
            SESSIONS.remove(auth.substring(7).trim());
        }
        return ResponseEntity.noContent().build();
    }

    static boolean isAuthorized(String auth) {
        if (auth == null || !auth.startsWith("Bearer ")) {
            return false;
        }
        String token = auth.substring(7).trim();
        Long expiry = SESSIONS.get(token);
        if (expiry == null) {
            return false;
        }
        if (System.currentTimeMillis() > expiry) {
            SESSIONS.remove(token);
            return false;
        }
        return true;
    }

    static boolean safeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    static String text(Map<String, String> body, String key) {
        String value = body.get(key);
        return value == null ? "" : value;
    }

    static void pauseBriefly() {
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------- Complaint API (student) ----------

    @PostMapping("/api/complaints")
    public ResponseEntity<?> create(@RequestBody Complaint in) {
        String error = validate(in);
        if (error != null) {
            return badRequest(error);
        }
        Complaint c = new Complaint();
        c.id = SEQUENCE.incrementAndGet();
        c.studentName = in.studentName.trim();
        c.roomNumber = in.roomNumber.trim();
        c.category = in.category;
        c.priority = in.priority == null ? "MEDIUM" : in.priority;
        c.description = in.description.trim();
        c.status = "OPEN";
        c.createdAt = now();
        c.updatedAt = c.createdAt;
        STORE.put(c.id, c);
        return ResponseEntity.status(HttpStatus.CREATED).body(c);
    }

    @GetMapping("/api/complaints/{id}")
    public ResponseEntity<?> get(@PathVariable long id) {
        Complaint c = STORE.get(id);
        if (c == null) {
            return notFound();
        }
        return ResponseEntity.ok(c);
    }

    /** Public feed of every complaint, newest first. Names and rooms are not included. */
    @GetMapping("/api/complaints/feed")
    public ResponseEntity<?> feed() {
        List<PublicComplaint> result = STORE.values().stream()
                .sorted(Comparator.comparingLong((Complaint c) -> c.id).reversed())
                .map(HostelComplaintApp::toPublic)
                .toList();
        return ResponseEntity.ok(result);
    }

    static PublicComplaint toPublic(Complaint c) {
        PublicComplaint p = new PublicComplaint();
        p.id = c.id;
        p.category = c.category;
        p.priority = c.priority;
        p.description = c.description;
        p.status = c.status;
        p.createdAt = c.createdAt;
        p.updatedAt = c.updatedAt;
        return p;
    }

    // ---------- Complaint API (warden, login required) ----------

    @GetMapping("/api/complaints")
    public ResponseEntity<?> list(@RequestHeader(value = "Authorization", required = false) String auth,
                                  @RequestParam(required = false) String status) {
        if (!isAuthorized(auth)) {
            return unauthorized();
        }
        List<Complaint> result = STORE.values().stream()
                .filter(c -> status == null || status.isEmpty() || c.status.equals(status))
                .sorted(Comparator.comparingLong((Complaint c) -> c.id).reversed())
                .toList();
        return ResponseEntity.ok(result);
    }

    @GetMapping("/api/complaints/stats")
    public ResponseEntity<?> stats(@RequestHeader(value = "Authorization", required = false) String auth) {
        if (!isAuthorized(auth)) {
            return unauthorized();
        }
        Map<String, Long> result = new LinkedHashMap<>();
        result.put("total", (long) STORE.size());
        for (String s : STATUSES) {
            result.put(s, STORE.values().stream().filter(c -> c.status.equals(s)).count());
        }
        return ResponseEntity.ok(result);
    }

    @PatchMapping("/api/complaints/{id}/status")
    public ResponseEntity<?> updateStatus(@RequestHeader(value = "Authorization", required = false) String auth,
                                          @PathVariable long id,
                                          @RequestBody Map<String, String> body) {
        if (!isAuthorized(auth)) {
            return unauthorized();
        }
        Complaint c = STORE.get(id);
        if (c == null) {
            return notFound();
        }
        String status = body.get("status");
        if (!STATUSES.contains(status)) {
            return badRequest("Please choose a valid status.");
        }
        String remarks = body.get("adminRemarks");
        if (remarks != null && remarks.trim().length() > 1000) {
            return badRequest("Remarks must be 1000 characters or fewer.");
        }
        c.status = status;
        if (remarks != null) {
            c.adminRemarks = remarks.trim();
        }
        c.updatedAt = now();
        return ResponseEntity.ok(c);
    }

    @DeleteMapping("/api/complaints/{id}")
    public ResponseEntity<?> delete(@RequestHeader(value = "Authorization", required = false) String auth,
                                    @PathVariable long id) {
        if (!isAuthorized(auth)) {
            return unauthorized();
        }
        if (STORE.remove(id) == null) {
            return notFound();
        }
        return ResponseEntity.noContent().build();
    }

    // ---------- Error handling ----------

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, String>> handleUnreadableBody() {
        return badRequest("The request data is missing or malformed.");
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, String>> handleBadPathValue() {
        return badRequest("The complaint ID must be a whole number.");
    }

    // ---------- Helpers ----------

    static String validate(Complaint c) {
        if (isBlank(c.studentName) || c.studentName.trim().length() > 100) {
            return "Please enter a valid name (max 100 characters).";
        }
        if (isBlank(c.roomNumber) || c.roomNumber.trim().length() > 20) {
            return "Please enter a valid room number (max 20 characters).";
        }
        if (!CATEGORIES.contains(c.category)) {
            return "Please select a valid category.";
        }
        if (c.priority != null && !PRIORITIES.contains(c.priority)) {
            return "Please choose a valid priority.";
        }
        if (isBlank(c.description)) {
            return "Please describe the problem.";
        }
        int length = c.description.trim().length();
        if (length < 10 || length > 1000) {
            return "Description must be between 10 and 1000 characters.";
        }
        return null;
    }

    static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    /** UTC timestamp with a Z suffix and millisecond precision, e.g. 2026-12-11T08:30:22.123Z */
    static String now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS).toString();
    }

    static ResponseEntity<Map<String, String>> badRequest(String message) {
        return ResponseEntity.badRequest().body(Map.of("message", message));
    }

    static ResponseEntity<Map<String, String>> notFound() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Complaint not found."));
    }

    static ResponseEntity<Map<String, String>> unauthorized() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Warden login required."));
    }

    // ---------- Embedded frontend (split into two constants to stay under the JVM string limit) ----------

    static final String PAGE_HTML = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>Hostel Care | Complaints</title>
<style>
:root{
  --bg:#f5f7fb;--surface:#ffffff;--surface-2:#f6f8fc;--ink:#0f172a;--ink-2:#334155;--muted:#64748b;--line:#e4e9f2;
  --brand:#4f46e5;--brand-600:#4338ca;--brand-50:#eef2ff;
  --open:#e11d48;--open-bg:#fff1f2;--prog:#b45309;--prog-bg:#fff7ed;--done:#059669;--done-bg:#ecfdf5;
  --shadow:0 1px 2px rgba(15,23,42,.04),0 10px 30px rgba(15,23,42,.06);
  color-scheme:light;
}
[data-theme=dark]{
  --bg:#0a0f1d;--surface:#111827;--surface-2:#182033;--ink:#e8edf7;--ink-2:#c5cde0;--muted:#8a95ad;--line:#243049;
  --brand:#818cf8;--brand-600:#a5b4fc;--brand-50:#1c2545;
  --open:#fb7185;--open-bg:#3b1420;--prog:#fbbf24;--prog-bg:#3a2a10;--done:#34d399;--done-bg:#0f2f27;
  --shadow:none;color-scheme:dark;
}
*{box-sizing:border-box}
html,body{margin:0}
body{font-family:Inter,system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;background:var(--bg);color:var(--ink);line-height:1.5;min-height:100vh;-webkit-font-smoothing:antialiased}
body::before{content:"";position:fixed;inset:0;background:radial-gradient(900px 500px at 100% -10%,rgba(124,58,237,.10),transparent 60%),radial-gradient(700px 400px at -10% 0%,rgba(79,70,229,.10),transparent 60%);pointer-events:none;z-index:-1}
h1,h2,h3,h4{margin:0;letter-spacing:-.015em}
.hidden{display:none!important}
.muted{color:var(--muted)}
.meta-sm{font-size:.8rem;color:var(--muted)}
.ico{flex:none;vertical-align:middle}

/* Top bar */
.topbar{position:sticky;top:0;z-index:30;height:66px;background:color-mix(in srgb,var(--surface) 82%,transparent);backdrop-filter:blur(14px) saturate(1.4);-webkit-backdrop-filter:blur(14px) saturate(1.4);border-bottom:1px solid var(--line);display:flex;align-items:center;justify-content:space-between;padding:0 22px;gap:12px}
.brand{display:flex;align-items:center;gap:11px;font-weight:800;font-size:1.05rem;letter-spacing:-.01em}
.logo{width:36px;height:36px;border-radius:11px;background:linear-gradient(135deg,var(--brand),#c026d3);display:grid;place-items:center;color:#fff;box-shadow:0 6px 16px rgba(99,102,241,.35)}
.top-actions{display:flex;align-items:center;gap:10px}
.modes{display:inline-flex;background:var(--surface-2);border:1px solid var(--line);border-radius:13px;padding:3px}
.mode{border:0;background:transparent;padding:8px 16px;border-radius:10px;font:inherit;font-weight:600;color:var(--muted);cursor:pointer;transition:.2s}
.mode.active{background:var(--surface);color:var(--ink);box-shadow:var(--shadow)}
.icon-btn{display:inline-flex;align-items:center;gap:7px;border:1px solid var(--line);background:var(--surface);color:var(--ink-2);border-radius:11px;padding:8px 12px;font:inherit;font-size:.88rem;font-weight:600;cursor:pointer;transition:.2s}
.icon-btn:hover{border-color:var(--brand);color:var(--brand)}

.page{max-width:1240px;margin:0 auto;padding:26px 22px 70px}

/* Hero */
.hero{position:relative;overflow:hidden;border-radius:24px;padding:34px 36px;margin-bottom:26px;background:linear-gradient(120deg,#4f46e5 0%,#7c3aed 55%,#c026d3 100%);color:#fff;display:grid;grid-template-columns:1fr auto;gap:24px;align-items:center;box-shadow:0 20px 50px rgba(79,70,229,.25)}
.hero::before{content:"";position:absolute;inset:0;background:radial-gradient(circle at 90% 10%,rgba(255,255,255,.25),transparent 32%),radial-gradient(circle at 5% 120%,rgba(255,255,255,.18),transparent 40%);pointer-events:none}
.hero::after{content:"";position:absolute;inset:0;background-image:radial-gradient(rgba(255,255,255,.18) 1px,transparent 1px);background-size:18px 18px;opacity:.5;-webkit-mask-image:linear-gradient(90deg,transparent,#000 70%);mask-image:linear-gradient(90deg,transparent,#000 70%);pointer-events:none}
.hero h1{font-size:2rem;line-height:1.15;position:relative;z-index:1}
.hero p{margin:10px 0 0;opacity:.9;position:relative;z-index:1;max-width:520px}
.hero-points{display:flex;gap:10px;flex-wrap:wrap;margin-top:20px;position:relative;z-index:1}
.pt{display:inline-flex;align-items:center;gap:8px;background:rgba(255,255,255,.15);border:1px solid rgba(255,255,255,.25);padding:7px 13px;border-radius:999px;font-size:.85rem;font-weight:600;backdrop-filter:blur(6px)}
.hero-art{position:relative;z-index:1;width:180px;height:150px;opacity:.95}
.hero-art svg{width:100%;height:100%}
@media(max-width:720px){.hero{grid-template-columns:1fr;padding:26px}.hero-art{display:none}}

/* Cards and fields */
.card{background:var(--surface);border:1px solid var(--line);border-radius:18px;padding:26px;box-shadow:var(--shadow)}
.stack{display:grid;gap:20px;align-content:start}
.card-head{display:flex;justify-content:space-between;align-items:center;gap:12px;margin-bottom:20px}
.card-head h2{font-size:1.12rem}
.sub{margin:4px 0 0;color:var(--muted);font-size:.92rem}
.form-row{display:grid;grid-template-columns:1fr 1fr;gap:16px}
@media(max-width:600px){.form-row{grid-template-columns:1fr}}
.field{display:flex;flex-direction:column;gap:7px;margin-bottom:20px}
.lbl{font-size:.88rem;font-weight:700;color:var(--ink-2)}
.input{font:inherit;padding:12px 14px;border:1px solid var(--line);border-radius:12px;background:var(--surface);color:var(--ink);width:100%;transition:border-color .15s,box-shadow .15s}
.input::placeholder{color:var(--muted);opacity:.75}
.input:focus{outline:none;border-color:var(--brand);box-shadow:0 0 0 4px var(--brand-50)}
.input.invalid{border-color:var(--open);box-shadow:0 0 0 4px var(--open-bg)}
textarea.input{resize:vertical;min-height:112px}
.hint{display:flex;justify-content:space-between;gap:8px;font-size:.8rem;color:var(--muted)}
.err{font-size:.82rem;color:var(--open);min-height:1.1em}
.draft{font-size:.8rem;color:var(--muted)}
.search-wrap{position:relative;max-width:440px;flex:1}
.search-wrap .s-ico{position:absolute;left:13px;top:50%;transform:translateY(-50%);color:var(--muted);pointer-events:none}
.search-wrap .input{padding-left:40px}

/* Category tiles */
.cats{display:grid;grid-template-columns:repeat(4,1fr);gap:12px;border-radius:16px}
.cats.invalid{outline:2px solid var(--open);outline-offset:6px}
@media(max-width:640px){.cats{grid-template-columns:repeat(2,1fr)}}
.tile,.choice{position:relative;display:block}
.tile input,.choice input{position:absolute;opacity:0;pointer-events:none}
.tile span{display:flex;flex-direction:column;align-items:center;gap:10px;border:1px solid var(--line);border-radius:16px;padding:16px 8px 14px;background:var(--surface);cursor:pointer;text-align:center;transition:transform .15s,border-color .15s,background .15s,box-shadow .15s}
.tile span:hover{transform:translateY(-2px);border-color:var(--c)}
.tile i{width:46px;height:46px;border-radius:15px;display:grid;place-items:center;background:color-mix(in srgb,var(--c) 16%,transparent);color:var(--c);transition:.2s}
.tile b{font-size:.86rem;color:var(--ink-2)}
.tile input:checked + span{border-color:var(--c);background:color-mix(in srgb,var(--c) 8%,var(--surface));box-shadow:0 0 0 3px color-mix(in srgb,var(--c) 18%,transparent)}
.tile input:checked + span i{background:var(--c);color:#fff}
.tile input:checked + span b{color:var(--ink)}
.tile input:focus-visible + span,.choice input:focus-visible + span{outline:2px solid var(--brand);outline-offset:2px}
.choices{display:grid;grid-template-columns:repeat(3,1fr);gap:10px}
@media(max-width:520px){.choices{grid-template-columns:1fr}}
.choice span{display:flex;flex-direction:column;gap:3px;border:1px solid var(--line);border-radius:14px;padding:13px 14px;background:var(--surface);cursor:pointer;transition:border-color .15s,background .15s,box-shadow .15s}
.choice b{display:flex;align-items:center;gap:8px;font-size:.93rem}
.choice small{color:var(--muted);font-size:.8rem}
.pdot{width:10px;height:10px;border-radius:50%;background:var(--c);display:inline-block}
.choice:hover span{border-color:var(--c)}
.choice input:checked + span{border-color:var(--c);background:color-mix(in srgb,var(--c) 7%,var(--surface));box-shadow:0 0 0 3px color-mix(in srgb,var(--c) 16%,transparent)}

/* Buttons */
.btn{display:inline-flex;align-items:center;justify-content:center;gap:8px;border:1px solid transparent;border-radius:12px;padding:12px 20px;font:inherit;font-weight:700;cursor:pointer;background:linear-gradient(135deg,var(--brand),#7c3aed);color:#fff;transition:transform .15s,box-shadow .2s,opacity .15s;white-space:nowrap;box-shadow:0 8px 20px rgba(79,70,229,.25)}
.btn:hover{transform:translateY(-1px);box-shadow:0 12px 26px rgba(79,70,229,.32)}
.btn:active{transform:translateY(0)}
.btn:disabled{opacity:.6;cursor:not-allowed;transform:none}
.btn.ghost{background:var(--surface);color:var(--ink-2);border-color:var(--line);box-shadow:none}
.btn.ghost:hover{background:var(--surface-2);color:var(--ink);box-shadow:none}
.btn.danger{background:var(--open);box-shadow:0 8px 20px rgba(225,29,72,.25)}
.btn.danger-ghost{background:transparent;color:var(--open);border-color:var(--line);box-shadow:none}
.btn.danger-ghost:hover{background:var(--open-bg);box-shadow:none}
.btn.sm{padding:8px 12px;font-size:.84rem;border-radius:10px}
.btn.block{width:100%}
.form-foot{display:flex;justify-content:space-between;align-items:center;gap:12px;margin-top:6px}
.spinner{width:16px;height:16px;border:2px solid rgba(255,255,255,.45);border-top-color:#fff;border-radius:50%;animation:spin .7s linear infinite;display:none}
.btn.loading .spinner{display:inline-block}
.btn.ghost.loading .spinner{border-color:rgba(127,127,127,.35);border-top-color:var(--brand)}
@keyframes spin{to{transform:rotate(360deg)}}

.alert{display:none;padding:12px 14px;border-radius:12px;font-size:.9rem;margin:4px 0 16px;background:var(--open-bg);color:var(--open)}
.alert.show{display:block}

/* Student layout */
.s-grid{display:grid;grid-template-columns:minmax(0,1.5fr) minmax(300px,1fr);gap:24px;align-items:start}
@media(max-width:960px){.s-grid{grid-template-columns:1fr}}
.success-card{text-align:center;padding:38px 26px}
.success-ring{width:80px;height:80px;margin:0 auto 14px;display:block}
.sr-bg{fill:var(--done-bg)}
.sr-tick{fill:none;stroke:var(--done);stroke-width:4;stroke-linecap:round;stroke-linejoin:round;stroke-dasharray:40;stroke-dashoffset:40;animation:draw .6s .15s ease forwards}
@keyframes draw{to{stroke-dashoffset:0}}
.ticket{font-size:2.5rem;font-weight:800;letter-spacing:-.02em;margin:8px 0 10px;background:linear-gradient(135deg,var(--brand),#c026d3);-webkit-background-clip:text;background-clip:text;color:transparent}
.row-actions{display:flex;gap:10px;justify-content:center;flex-wrap:wrap;margin-top:24px}
.row{display:flex;gap:10px}
.row .input{flex:1;min-width:0}
.steps{margin:0;padding:0;list-style:none;display:grid;gap:14px}
.steps li{display:flex;gap:12px;color:var(--ink-2);font-size:.92rem;align-items:flex-start}
.steps .n{width:30px;height:30px;border-radius:10px;background:var(--brand-50);color:var(--brand);display:grid;place-items:center;font-weight:800;flex:none;font-size:.85rem}
.section-title{display:flex;justify-content:space-between;align-items:center;gap:12px;margin-bottom:16px;flex-wrap:wrap}
.count-pill{font-size:.8rem;background:var(--surface-2);border:1px solid var(--line);border-radius:999px;padding:2px 10px;color:var(--muted);font-weight:700}
.you{display:inline-flex;align-items:center;background:var(--brand);color:#fff;font-size:.7rem;font-weight:700;padding:2px 8px;border-radius:999px;letter-spacing:.02em}

/* Stepper */
.stepper{position:relative;display:flex;justify-content:space-between;margin:20px 0 6px}
.stepper .track,.stepper .fill{position:absolute;left:15px;top:14px;height:4px;border-radius:4px}
.stepper .track{right:15px;background:var(--line)}
.stepper .fill{background:linear-gradient(90deg,var(--brand),#c026d3);transition:width .7s ease}
.step{position:relative;z-index:1;display:flex;flex-direction:column;align-items:center;gap:8px;flex:1;font-size:.8rem;color:var(--muted);text-align:center}
.dot{width:30px;height:30px;border-radius:50%;background:var(--surface);border:2px solid var(--line);display:grid;place-items:center;color:var(--muted);font-size:.8rem;font-weight:700}
.step.done .dot{background:var(--brand);border-color:var(--brand);color:#fff}
.step.current .dot{border-color:var(--brand);color:var(--brand);animation:pulse 1.8s infinite}
.step.done{color:var(--ink-2)}
.step.current{color:var(--brand);font-weight:700}
@keyframes pulse{0%{box-shadow:0 0 0 0 color-mix(in srgb,var(--brand) 45%,transparent)}100%{box-shadow:0 0 0 10px transparent}}

/* Track details */
.detail{border:1px solid var(--line);border-radius:16px;padding:16px 18px;margin-top:16px;background:var(--surface-2)}
.detail dl{display:grid;grid-template-columns:auto 1fr;gap:10px 18px;margin:0}
.detail dt{color:var(--muted);font-size:.86rem}
.detail dd{margin:0;font-size:.94rem;word-break:break-word}
.remarks{margin-top:14px;padding:14px 16px;border-radius:14px;background:linear-gradient(135deg,var(--brand-50),transparent);border:1px solid var(--line);font-size:.92rem}
.remarks b{display:flex;align-items:center;gap:6px;font-size:.78rem;color:var(--brand);text-transform:uppercase;letter-spacing:.06em;margin-bottom:4px}

/* Avatar, chips, badges */
.avatar{width:42px;height:42px;border-radius:14px;display:grid;place-items:center;font-weight:800;font-size:.95rem;flex:none;color:hsl(var(--h) 70% 32%);background:hsl(var(--h) 90% 92%)}
[data-theme=dark] .avatar{color:hsl(var(--h) 90% 82%);background:hsl(var(--h) 45% 22%)}
.cat-chip{display:inline-flex;align-items:center;gap:6px;padding:3px 10px;border-radius:999px;background:color-mix(in srgb,var(--c) 14%,transparent);color:var(--c);font-size:.78rem;font-weight:700;white-space:nowrap}
.badge{display:inline-flex;align-items:center;gap:6px;padding:3px 10px;border-radius:999px;font-size:.78rem;font-weight:700;white-space:nowrap}
.badge::before{content:"";width:6px;height:6px;border-radius:50%;background:currentColor}
.st-OPEN{background:var(--open-bg);color:var(--open)}
.st-IN_PROGRESS{background:var(--prog-bg);color:var(--prog)}
.st-RESOLVED{background:var(--done-bg);color:var(--done)}
.pr-LOW{background:rgba(14,165,233,.13);color:#0284c7}
.pr-MEDIUM{background:var(--brand-50);color:var(--brand)}
.pr-HIGH{background:var(--open-bg);color:var(--open)}
.overdue{display:inline-flex;align-items:center;gap:4px;background:var(--open);color:#fff;font-size:.72rem;font-weight:700;padding:3px 9px;border-radius:999px}

/* Login split screen */
.auth{display:grid;grid-template-columns:1.05fr 1fr;max-width:980px;margin:14px auto;border-radius:24px;overflow:hidden;background:var(--surface);border:1px solid var(--line);box-shadow:var(--shadow);min-height:540px}
.auth-art{position:relative;padding:44px;color:#fff;background:linear-gradient(150deg,#4f46e5,#7c3aed 60%,#c026d3);display:flex;flex-direction:column;justify-content:space-between;overflow:hidden}
.auth-art::after{content:"";position:absolute;inset:0;background-image:radial-gradient(rgba(255,255,255,.18) 1px,transparent 1px);background-size:20px 20px;pointer-events:none}
.auth-art h2{font-size:1.8rem;line-height:1.2;position:relative;z-index:1}
.auth-art p{opacity:.88;position:relative;z-index:1}
.auth-art svg{position:relative;z-index:1;width:100%;max-width:300px;margin-top:24px}
.auth-form{padding:44px 40px;display:flex;flex-direction:column;justify-content:center}
.auth-form h3{font-size:1.4rem}
@media(max-width:760px){.auth{grid-template-columns:1fr}.auth-art{display:none}.auth-form{padding:30px 24px}}

/* Warden console */
.w-grid{display:grid;grid-template-columns:230px minmax(0,1fr);gap:24px;align-items:start}
@media(max-width:900px){.w-grid{grid-template-columns:1fr}}
.side{position:sticky;top:90px;background:var(--surface);border:1px solid var(--line);border-radius:18px;padding:12px;box-shadow:var(--shadow)}
.side-title{font-size:.72rem;text-transform:uppercase;letter-spacing:.09em;color:var(--muted);padding:8px 10px 6px;font-weight:800}
.nav-item{width:100%;display:flex;justify-content:space-between;align-items:center;gap:8px;border:0;background:transparent;padding:11px 12px;border-radius:12px;font:inherit;color:var(--ink-2);font-weight:600;cursor:pointer;text-align:left;transition:background .15s}
.nav-item:hover{background:var(--surface-2)}
.nav-item.active{background:linear-gradient(90deg,var(--brand-50),transparent);color:var(--brand);box-shadow:inset 3px 0 0 var(--brand)}
.count{font-size:.76rem;background:var(--surface-2);border-radius:999px;padding:1px 9px;color:var(--muted);min-width:28px;text-align:center;font-weight:700}
.nav-item.active .count{background:var(--surface);color:var(--brand)}
@media(max-width:900px){
  .side{position:static;display:flex;gap:6px;overflow-x:auto}
  .side-title{display:none}
  .nav-item{width:auto;white-space:nowrap}
}

.dash{display:grid;grid-template-columns:240px minmax(0,1fr);gap:16px;margin-bottom:18px}
@media(max-width:800px){.dash{grid-template-columns:1fr}}
.ring-card{display:flex;align-items:center;gap:18px}
.ring-wrap{position:relative;width:104px;height:104px;flex:none}
.ring-wrap svg{width:100%;height:100%}
.ring-bg{fill:none;stroke:var(--line);stroke-width:11}
.ring-fg{fill:none;stroke:var(--done);stroke-width:11;stroke-linecap:round;transform:rotate(-90deg);transform-origin:52px 52px;transition:stroke-dasharray .8s ease}
.ring-val{position:absolute;inset:0;display:grid;place-items:center;text-align:center;font-weight:800;font-size:1.2rem;line-height:1.1}
.ring-val small{display:block;font-size:.68rem;color:var(--muted);font-weight:600;margin-top:2px}
.kpis{display:grid;grid-template-columns:repeat(3,1fr);gap:12px}
@media(max-width:700px){.kpis{grid-template-columns:1fr 1fr}}
.kpi{background:var(--surface);border:1px solid var(--line);border-radius:16px;padding:16px 18px;box-shadow:var(--shadow);position:relative;overflow:hidden}
.kpi::after{content:"";position:absolute;left:0;right:0;top:0;height:3px;background:var(--c,var(--muted))}
.kpi span{display:flex;align-items:center;gap:6px;color:var(--muted);font-size:.84rem;font-weight:700}
.kpi strong{display:block;font-size:1.75rem;margin-top:4px;letter-spacing:-.02em}
.kpi.bad{--c:var(--open)}
.kpi.warn{--c:var(--prog)}
.kpi.good{--c:var(--done)}
.kpi.open{--c:var(--brand)}

.toolbar{display:flex;gap:12px;align-items:center;justify-content:space-between;margin-bottom:14px;flex-wrap:wrap}
.live{font-size:.82rem;color:var(--muted);display:flex;align-items:center;gap:7px;white-space:nowrap}
.live::before{content:"";width:8px;height:8px;border-radius:50%;background:var(--done);box-shadow:0 0 0 4px color-mix(in srgb,var(--done) 20%,transparent)}
.live.off::before{background:var(--open);box-shadow:0 0 0 4px color-mix(in srgb,var(--open) 20%,transparent)}

.list{display:grid;gap:10px}
.item{display:grid;grid-template-columns:auto minmax(0,1fr) auto;gap:16px;align-items:center;background:var(--surface);border:1px solid var(--line);border-left:4px solid var(--pc,var(--line));border-radius:16px;padding:15px 18px;cursor:pointer;transition:transform .15s,border-color .15s,box-shadow .15s}
.item.noav{grid-template-columns:minmax(0,1fr) auto}
.item.own{background:linear-gradient(90deg,var(--brand-50),var(--surface) 60%)}
.item:hover,.item:focus-visible{transform:translateY(-1px);box-shadow:var(--shadow);border-color:color-mix(in srgb,var(--pc,var(--brand)) 50%,var(--line));outline:none}
.p-HIGH{--pc:var(--open)}
.p-MEDIUM{--pc:var(--brand)}
.p-LOW{--pc:#0ea5e9}
.item-main{min-width:0}
.item-title{font-weight:700;display:flex;gap:8px;align-items:baseline;flex-wrap:wrap}
.item-title .id{font-size:.8rem;color:var(--muted);font-weight:600}
.item-meta{font-size:.84rem;color:var(--muted);margin-top:4px;display:flex;gap:10px;align-items:center;flex-wrap:wrap}
.item-desc{color:var(--ink-2);font-size:.9rem;margin-top:6px;display:-webkit-box;-webkit-line-clamp:1;-webkit-box-orient:vertical;overflow:hidden}
.item-right{display:flex;flex-direction:column;align-items:flex-end;gap:7px;text-align:right}
.item-right .flags{display:flex;gap:6px;align-items:center;flex-wrap:wrap;justify-content:flex-end}
@media(max-width:640px){
  .item{grid-template-columns:auto minmax(0,1fr)}
  .item.noav{grid-template-columns:minmax(0,1fr)}
  .item-right{grid-column:1/-1;flex-direction:row;align-items:center;justify-content:space-between}
  .item-right .flags{justify-content:flex-start}
}
.skel{background:linear-gradient(90deg,var(--surface-2) 25%,var(--line) 50%,var(--surface-2) 75%);background-size:200% 100%;animation:shimmer 1.3s infinite;border-radius:12px}
@keyframes shimmer{to{background-position:-200% 0}}
.skel-card{height:92px;border-radius:16px}
.empty{text-align:center;padding:60px 20px;background:var(--surface);border:1px dashed var(--line);border-radius:18px}
.empty-art{width:64px;height:64px;margin:0 auto 14px;border-radius:20px;display:grid;place-items:center;background:var(--brand-50);color:var(--brand)}
.empty strong{display:block;font-size:1.05rem;margin-bottom:4px}
.empty p{margin:0;color:var(--muted)}

/* Drawer */
.backdrop{position:fixed;inset:0;background:rgba(10,15,29,.45);backdrop-filter:blur(2px);opacity:0;pointer-events:none;transition:opacity .2s;z-index:35}
.backdrop.show{opacity:1;pointer-events:auto}
.drawer{position:fixed;top:0;right:0;height:100%;width:min(500px,100%);background:var(--surface);box-shadow:-24px 0 60px rgba(0,0,0,.2);transform:translateX(105%);transition:transform .28s cubic-bezier(.2,.8,.2,1);display:flex;flex-direction:column;z-index:40}
.drawer.open{transform:none}
.drawer-head{padding:22px 24px;border-bottom:1px solid var(--line);display:flex;justify-content:space-between;align-items:flex-start;gap:12px;background:linear-gradient(135deg,var(--brand-50),transparent)}
.drawer-head h3{font-size:1.2rem}
.drawer-head .who-line{display:flex;gap:12px;align-items:center}
.drawer-body{padding:22px 24px;overflow:auto;flex:1}
.drawer-foot{padding:16px 24px;border-top:1px solid var(--line);display:flex;justify-content:space-between;gap:10px;flex-wrap:wrap}
.sect{font-size:.8rem;font-weight:800;text-transform:uppercase;letter-spacing:.08em;color:var(--muted);margin:24px 0 12px}

/* Toasts */
.toasts{position:fixed;right:20px;bottom:20px;display:flex;flex-direction:column;gap:10px;z-index:60}
.toast{display:flex;align-items:center;gap:10px;background:var(--ink);color:var(--surface);padding:13px 16px;border-radius:14px;box-shadow:0 12px 32px rgba(0,0,0,.22);min-width:250px;max-width:370px;font-size:.92rem;font-weight:600;animation:slide .3s cubic-bezier(.2,.8,.2,1)}
.toast.error{background:var(--open);color:#fff}
.toast.success{background:var(--done);color:#fff}
@keyframes slide{from{transform:translateY(12px);opacity:0}to{transform:none;opacity:1}}
</style>
</head>
<body>

<header class="topbar">
  <div class="brand"><div class="logo" data-icon="building" data-size="19"></div><span>Hostel Care</span></div>
  <div class="top-actions">
    <div class="modes" role="tablist" aria-label="Portal mode">
      <button class="mode active" role="tab" data-mode="student">Student</button>
      <button class="mode" role="tab" data-mode="warden">Warden</button>
    </div>
    <button class="icon-btn" id="themeBtn" aria-label="Toggle dark mode" title="Toggle theme"></button>
    <button class="icon-btn hidden" id="logoutBtn"><span data-icon="logout" data-size="16"></span>Sign out</button>
  </div>
</header>

<main class="page">

  <!-- ================= STUDENT ================= -->
  <section id="studentView" class="view">
    <div class="hero">
      <div>
        <h1>Something not working in your room?</h1>
        <p>Tell us what happened. You will get a complaint ID and can follow every update until it is fixed.</p>
        <div class="hero-points">
          <span class="pt"><span data-icon="clock" data-size="15"></span>Reviewed quickly</span>
          <span class="pt"><span data-icon="check" data-size="15"></span>Live status updates</span>
          <span class="pt"><span data-icon="shield" data-size="15"></span>Private to hostel staff</span>
        </div>
      </div>
      <div class="hero-art" aria-hidden="true">
        <svg viewBox="0 0 180 150" fill="none">
          <rect x="30" y="20" width="120" height="120" rx="14" fill="rgba(255,255,255,.14)" stroke="rgba(255,255,255,.5)" stroke-width="2"/>
          <rect x="48" y="38" width="28" height="24" rx="5" fill="rgba(255,255,255,.55)"/>
          <rect x="104" y="38" width="28" height="24" rx="5" fill="rgba(255,255,255,.3)"/>
          <rect x="48" y="74" width="28" height="24" rx="5" fill="rgba(255,255,255,.3)"/>
          <rect x="104" y="74" width="28" height="24" rx="5" fill="rgba(255,255,255,.55)"/>
          <rect x="72" y="112" width="36" height="28" rx="6" fill="rgba(255,255,255,.7)"/>
          <circle cx="150" cy="40" r="14" fill="#fde68a"/>
          <path d="M150 28v-4M150 56v4M138 40h-4M166 40h-4M142 32l-3-3M158 48l3 3M158 32l3-3M142 48l-3 3" stroke="#fde68a" stroke-width="2" stroke-linecap="round"/>
        </svg>
      </div>
    </div>

    <div class="s-grid">
      <div class="stack">
        <section class="card" id="formCard">
          <form id="complaintForm" novalidate>
            <div class="card-head">
              <div><h2>New complaint</h2><p class="sub">Fields marked by a label are required.</p></div>
              <span class="draft" id="draftNote"></span>
            </div>

            <div class="form-row">
              <div class="field">
                <label class="lbl" for="studentName">Full name</label>
                <input class="input" id="studentName" maxlength="100" autocomplete="name" placeholder="As in hostel records">
                <div class="err" id="studentName-err"></div>
              </div>
              <div class="field">
                <label class="lbl" for="roomNumber">Room number</label>
                <input class="input" id="roomNumber" maxlength="20" autocomplete="off" placeholder="e.g. B-204">
                <div class="err" id="roomNumber-err"></div>
              </div>
            </div>

            <div class="field">
              <span class="lbl">What is the issue about?</span>
              <div class="cats" id="category" role="radiogroup" aria-label="Category">
                <label class="tile" style="--c:#f59e0b"><input type="radio" name="category" value="ELECTRICAL"><span><i data-icon="zap" data-size="22"></i><b>Electrical</b></span></label>
                <label class="tile" style="--c:#0ea5e9"><input type="radio" name="category" value="PLUMBING"><span><i data-icon="droplet" data-size="22"></i><b>Plumbing</b></span></label>
                <label class="tile" style="--c:#10b981"><input type="radio" name="category" value="CLEANLINESS"><span><i data-icon="sparkles" data-size="22"></i><b>Cleanliness</b></span></label>
                <label class="tile" style="--c:#f97316"><input type="radio" name="category" value="FOOD"><span><i data-icon="utensils" data-size="22"></i><b>Food / Mess</b></span></label>
                <label class="tile" style="--c:#6366f1"><input type="radio" name="category" value="INTERNET"><span><i data-icon="wifi" data-size="22"></i><b>Wi-Fi</b></span></label>
                <label class="tile" style="--c:#ef4444"><input type="radio" name="category" value="SECURITY"><span><i data-icon="shield" data-size="22"></i><b>Security</b></span></label>
                <label class="tile" style="--c:#a855f7"><input type="radio" name="category" value="FURNITURE"><span><i data-icon="armchair" data-size="22"></i><b>Furniture</b></span></label>
                <label class="tile" style="--c:#64748b"><input type="radio" name="category" value="OTHER"><span><i data-icon="message" data-size="22"></i><b>Other</b></span></label>
              </div>
              <div class="err" id="category-err"></div>
            </div>

            <div class="field">
              <span class="lbl">How urgent is it?</span>
              <div class="choices">
                <label class="choice" style="--c:#0ea5e9"><input type="radio" name="priority" value="LOW"><span><b><i class="pdot"></i>Low</b><small>Can wait a few days</small></span></label>
                <label class="choice" style="--c:#4f46e5"><input type="radio" name="priority" value="MEDIUM" checked><span><b><i class="pdot"></i>Medium</b><small>Affects daily comfort</small></span></label>
                <label class="choice" style="--c:#e11d48"><input type="radio" name="priority" value="HIGH"><span><b><i class="pdot"></i>High</b><small>Safety or health risk</small></span></label>
              </div>
            </div>

            <div class="field">
              <label class="lbl" for="description">Describe the problem</label>
              <textarea class="input" id="description" rows="4" maxlength="1000" placeholder="What happened, where exactly, and since when?"></textarea>
              <div class="hint"><span class="err" id="description-err"></span><span id="count">0 / 1000</span></div>
            </div>

            <div class="alert" id="formAlert" role="alert"></div>
            <div class="form-foot">
              <button type="button" class="btn ghost" id="clearBtn">Clear</button>
              <button type="submit" class="btn" id="submitBtn"><span class="spinner"></span>Submit complaint</button>
            </div>
          </form>
        </section>

        <section class="card success-card hidden" id="successPanel" aria-live="polite">
          <svg class="success-ring" viewBox="0 0 80 80" aria-hidden="true">
            <circle class="sr-bg" cx="40" cy="40" r="38"/>
            <path class="sr-tick" d="M24 41l10 10 22-23"/>
          </svg>
          <h2>Complaint registered</h2>
          <p class="sub">Keep this ID handy. You can track it any time.</p>
          <div class="ticket" id="sTicket">#0</div>
          <span class="badge st-OPEN" id="sStatus">Open</span>
          <div class="row-actions">
            <button class="btn ghost" id="copyBtn"><span data-icon="copy" data-size="16"></span>Copy ID</button>
            <button class="btn" id="sTrack"><span data-icon="arrow" data-size="16"></span>Track it</button>
            <button class="btn ghost" id="sNew">Report another</button>
          </div>
        </section>
      </div>

      <aside class="stack">
        <section class="card">
          <div class="card-head"><div><h2>Track a complaint</h2><p class="sub">Enter the ID you received.</p></div></div>
          <div class="row">
            <input class="input" id="trackId" type="number" min="1" placeholder="Complaint ID" aria-label="Complaint ID">
            <button class="btn" id="trackBtn"><span class="spinner"></span>Check</button>
          </div>
          <div class="alert" id="trackAlert" role="alert"></div>
          <div id="trackResult"></div>
        </section>

        <section class="card">
          <div class="section-title">
            <div>
              <h2 style="font-size:1.12rem">Complaint list</h2>
              <p class="sub">Every complaint raised in the hostel. Refreshes automatically.</p>
            </div>
            <span class="count-pill" id="feedCount">0</span>
          </div>
          <div class="list" id="allList"></div>
        </section>

        <section class="card">
          <div class="card-head"><h2>What happens next</h2></div>
          <ol class="steps">
            <li><span class="n">1</span><span>The warden reviews it. Safety issues are handled first.</span></li>
            <li><span class="n">2</span><span>The status changes to In progress when work starts.</span></li>
            <li><span class="n">3</span><span>It is marked Resolved once fixed, with remarks from the warden.</span></li>
          </ol>
        </section>
      </aside>
    </div>
  </section>

  <!-- ================= WARDEN ================= -->
  <section id="wardenView" class="view hidden">

    <div id="loginPanel">
      <div class="auth">
        <div class="auth-art">
          <div>
            <h2>Warden console</h2>
            <p>Review, prioritise and close complaints across every block.</p>
          </div>
          <svg viewBox="0 0 300 200" fill="none" aria-hidden="true">
            <rect x="60" y="30" width="180" height="150" rx="18" fill="rgba(255,255,255,.14)" stroke="rgba(255,255,255,.45)" stroke-width="2"/>
            <rect x="84" y="56" width="50" height="34" rx="8" fill="rgba(255,255,255,.55)"/>
            <rect x="166" y="56" width="50" height="34" rx="8" fill="rgba(255,255,255,.28)"/>
            <rect x="84" y="104" width="50" height="34" rx="8" fill="rgba(255,255,255,.28)"/>
            <rect x="166" y="104" width="50" height="34" rx="8" fill="rgba(255,255,255,.55)"/>
            <circle cx="232" cy="46" r="18" fill="#fde68a"/>
            <path d="M226 46l4 4 8-9" stroke="#7c3aed" stroke-width="3" stroke-linecap="round" stroke-linejoin="round"/>
          </svg>
        </div>
        <div class="auth-form">
          <h3>Sign in</h3>
          <p class="sub" style="margin-bottom:24px">Use your warden credentials to continue.</p>
          <form id="loginForm" novalidate>
            <div class="field">
              <label class="lbl" for="loginUser">Username</label>
              <input class="input" id="loginUser" autocomplete="username">
            </div>
            <div class="field">
              <label class="lbl" for="loginPass">Password</label>
              <input class="input" id="loginPass" type="password" autocomplete="current-password">
            </div>
            <div class="alert" id="loginAlert" role="alert"></div>
            <button type="submit" class="btn block" id="loginBtn"><span class="spinner"></span>Sign in</button>
          </form>
        </div>
      </div>
    </div>

    <div id="console" class="w-grid hidden">
      <aside class="side">
        <div class="side-title">Queue</div>
        <button class="nav-item active" data-filter="ALL">All complaints <span class="count" id="n-ALL">0</span></button>
        <button class="nav-item" data-filter="ATTENTION">Needs attention <span class="count" id="n-ATTENTION">0</span></button>
        <button class="nav-item" data-filter="OPEN">Open <span class="count" id="n-OPEN">0</span></button>
        <button class="nav-item" data-filter="IN_PROGRESS">In progress <span class="count" id="n-IN_PROGRESS">0</span></button>
        <button class="nav-item" data-filter="RESOLVED">Resolved <span class="count" id="n-RESOLVED">0</span></button>
      </aside>

      <div>
        <div class="dash">
          <div class="card ring-card">
            <div class="ring-wrap">
              <svg viewBox="0 0 104 104" aria-hidden="true">
                <circle class="ring-bg" cx="52" cy="52" r="42"/>
                <circle class="ring-fg" id="ringFg" cx="52" cy="52" r="42" stroke-dasharray="0 264"/>
              </svg>
              <div class="ring-val"><div><span id="ringPct">0%</span><small>resolved</small></div></div>
            </div>
            <div>
              <h3 style="font-size:1rem">Resolution rate</h3>
              <p class="sub" id="ringText">Waiting for data</p>
            </div>
          </div>
          <div class="kpis">
            <div class="kpi open"><span data-icon="inbox" data-size="15"></span>Open<strong id="k-open">0</strong></div>
            <div class="kpi warn"><span data-icon="clock" data-size="15"></span>In progress<strong id="k-prog">0</strong></div>
            <div class="kpi bad"><span data-icon="alert" data-size="15"></span>Overdue<strong id="k-over">0</strong></div>
          </div>
        </div>

        <div class="toolbar">
          <div class="search-wrap">
            <span class="s-ico" data-icon="search" data-size="17"></span>
            <input class="input" id="search" placeholder="Search name, room, category (press /)" aria-label="Search complaints">
          </div>
          <span class="live" id="live">Loading</span>
        </div>
        <div class="list" id="list"></div>
      </div>
    </div>
  </section>
</main>

<div class="backdrop" id="backdrop"></div>
<aside class="drawer" id="drawer" aria-hidden="true" aria-labelledby="drTitle">
  <div class="drawer-head">
    <div class="who-line" id="drHead"></div>
    <button class="icon-btn" id="drClose" aria-label="Close panel"><span data-icon="x" data-size="16"></span></button>
  </div>
  <div class="drawer-body">
    <div id="drStepper"></div>
    <div class="detail"><dl id="drDetails"></dl></div>

    <h4 class="sect">Update status</h4>
    <div class="choices" id="drStatusGroup">
      <label class="choice" style="--c:#e11d48"><input type="radio" name="drStatus" value="OPEN"><span><b><i class="pdot"></i>Open</b><small>Not started yet</small></span></label>
      <label class="choice" style="--c:#b45309"><input type="radio" name="drStatus" value="IN_PROGRESS"><span><b><i class="pdot"></i>In progress</b><small>Work has started</small></span></label>
      <label class="choice" style="--c:#059669"><input type="radio" name="drStatus" value="RESOLVED"><span><b><i class="pdot"></i>Resolved</b><small>Fixed and checked</small></span></label>
    </div>

    <label class="lbl" for="drRemarks" style="display:block;margin:22px 0 6px">Remarks for the student</label>
    <textarea class="input" id="drRemarks" maxlength="1000" rows="4" placeholder="Shown to the student when they track this complaint."></textarea>
    <div class="hint"><span></span><span id="drCount">0 / 1000</span></div>
    <div class="alert" id="drAlert" role="alert"></div>
  </div>
  <div class="drawer-foot">
    <button class="btn danger-ghost" id="dDelete"><span data-icon="trash" data-size="16"></span><span>Delete complaint</span></button>
    <button class="btn" id="drSave"><span class="spinner"></span>Save update</button>
  </div>
</aside>

<div class="toasts" id="toasts" aria-live="polite"></div>
""";

    static final String PAGE_JS = """
<script>
const ICON = {
  zap: ['M13 2L3 14h9l-1 8 10-12h-9l1-8z'],
  droplet: ['M12 2.7s-6 6.3-6 11a6 6 0 0 0 12 0c0-4.7-6-11-6-11z'],
  sparkles: ['M12 3l1.8 4.7L18.5 9.5l-4.7 1.8L12 16l-1.8-4.7L5.5 9.5l4.7-1.8z', 'M19 16l.8 2.2L22 19l-2.2.8L19 22l-.8-2.2L16 19l2.2-.8z'],
  utensils: ['M4 3v7a3 3 0 0 0 3 3v8', 'M7 3v4', 'M10 3v7a3 3 0 0 1-3 3', 'M17 21V3c-2 0-4 2.5-4 7v3h4'],
  wifi: ['M5 12.5a10 10 0 0 1 14 0', 'M8.5 16a5 5 0 0 1 7 0', 'M12 20h.01'],
  shield: ['M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z'],
  armchair: ['M4 11V8a3 3 0 0 1 3-3h10a3 3 0 0 1 3 3v3', 'M2 12.5a2 2 0 0 1 4 0V15h12v-2.5a2 2 0 0 1 4 0V19H2z', 'M6 19v2M18 19v2'],
  message: ['M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z'],
  building: ['M3 21h18', 'M5 21V7l7-4 7 4v14', 'M9 9h2M13 9h2M9 13h2M13 13h2', 'M10 21v-4h4v4'],
  logout: ['M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4', 'M16 17l5-5-5-5', 'M21 12H9'],
  check: ['M20 6L9 17l-5-5'],
  search: ['M11 19a8 8 0 1 0 0-16 8 8 0 0 0 0 16z', 'M21 21l-4.35-4.35'],
  clock: ['M12 22a10 10 0 1 0 0-20 10 10 0 0 0 0 20z', 'M12 6v6l4 2'],
  alert: ['M10.3 3.9L1.8 18a2 2 0 0 0 1.7 3h17a2 2 0 0 0 1.7-3L13.7 3.9a2 2 0 0 0-3.4 0z', 'M12 9v4', 'M12 17h.01'],
  copy: ['M9 9h11v11H9z', 'M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1'],
  trash: ['M3 6h18', 'M8 6V4h8v2', 'M19 6l-1 14H6L5 6'],
  sun: ['M12 17a5 5 0 1 0 0-10 5 5 0 0 0 0 10z', 'M12 1v2M12 21v2M4.2 4.2l1.4 1.4M18.4 18.4l1.4 1.4M1 12h2M21 12h2M4.2 19.8l1.4-1.4M18.4 5.6l1.4-1.4'],
  moon: ['M21 12.8A9 9 0 1 1 11.2 3a7 7 0 0 0 9.8 9.8z'],
  arrow: ['M5 12h14', 'M12 5l7 7-7 7'],
  inbox: ['M22 12h-6l-2 3h-4l-2-3H2', 'M5.5 5.1L2 12v6a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2v-6l-3.5-6.9A2 2 0 0 0 16.8 4H7.2a2 2 0 0 0-1.7 1.1z'],
  x: ['M18 6L6 18', 'M6 6l12 12']
};
function icon(name, size = 18) {
  const paths = ICON[name] || ICON.message;
  return `<svg class="ico" width="${size}" height="${size}" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${paths.map(d => `<path d="${d}"/>`).join('')}</svg>`;
}
document.querySelectorAll('[data-icon]').forEach(el => {
  el.innerHTML = icon(el.dataset.icon, Number(el.dataset.size) || 18);
});

const BASE = '/api';
const STATUS = { OPEN: 'Open', IN_PROGRESS: 'In progress', RESOLVED: 'Resolved' };
const PRIORITY = { LOW: 'Low', MEDIUM: 'Medium', HIGH: 'High' };
const CATEGORY = {
  ELECTRICAL: { label: 'Electrical', icon: 'zap', color: '#f59e0b' },
  PLUMBING: { label: 'Plumbing', icon: 'droplet', color: '#0ea5e9' },
  CLEANLINESS: { label: 'Cleanliness', icon: 'sparkles', color: '#10b981' },
  FOOD: { label: 'Food / Mess', icon: 'utensils', color: '#f97316' },
  INTERNET: { label: 'Wi-Fi', icon: 'wifi', color: '#6366f1' },
  SECURITY: { label: 'Security', icon: 'shield', color: '#ef4444' },
  FURNITURE: { label: 'Furniture', icon: 'armchair', color: '#a855f7' },
  OTHER: { label: 'Other', icon: 'message', color: '#64748b' }
};
const SLA_HOURS = { HIGH: 48, MEDIUM: 96, LOW: 168 };
const STEPS = ['OPEN', 'IN_PROGRESS', 'RESOLVED'];
const STEP_LABEL = { OPEN: 'Reported', IN_PROGRESS: 'In progress', RESOLVED: 'Resolved' };

const $ = id => document.getElementById(id);

let token = sessionStorage.getItem('wardenToken');
let complaints = [];
let loaded = false;
let filter = 'ALL';
let query = '';
let openId = null;
let lastLoaded = null;
let refreshTimer = null;
let draftTimer = null;
let armTimer = null;
let feedTimer = null;

// ---------- Helpers ----------

function esc(v) {
  return String(v ?? '').replace(/[&<>"']/g, ch => ({
    '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
  }[ch]));
}
function fmt(v) {
  return v ? new Date(v).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' }) : '-';
}
function agoText(ms) {
  if (Number.isNaN(ms)) return '-';
  const s = Math.max(0, (Date.now() - ms) / 1000);
  if (s < 60) return 'just now';
  if (s < 3600) return Math.floor(s / 60) + ' min ago';
  if (s < 86400) return Math.floor(s / 3600) + ' h ago';
  const d = Math.floor(s / 86400);
  return d + (d === 1 ? ' day ago' : ' days ago');
}
function ago(v) {
  return v ? agoText(new Date(v).getTime()) : '-';
}
function isOverdue(c) {
  return c.status !== 'RESOLVED' && (Date.now() - new Date(c.createdAt).getTime()) / 3600000 > SLA_HOURS[c.priority];
}
function needsAttention(c) {
  return c.status !== 'RESOLVED' && (c.priority === 'HIGH' || isOverdue(c));
}
function avatar(name) {
  const parts = String(name || '?').trim().split(' ').filter(Boolean);
  const initials = (parts[0] ? parts[0][0] : '?') + (parts.length > 1 ? parts[parts.length - 1][0] : '');
  const hue = [...String(name || '')].reduce((h, ch) => h + ch.charCodeAt(0), 0) % 360;
  return `<span class="avatar" style="--h:${hue}">${esc(initials.toUpperCase())}</span>`;
}
function statusBadge(s) { return `<span class="badge st-${s}">${STATUS[s] || esc(s)}</span>`; }
function prioBadge(p) { return `<span class="badge pr-${p}">${PRIORITY[p] || esc(p)}</span>`; }
function catChip(c) {
  const cat = CATEGORY[c] || CATEGORY.OTHER;
  return `<span class="cat-chip" style="--c:${cat.color}">${icon(cat.icon, 14)}${esc(cat.label)}</span>`;
}
function stepper(status) {
  const cur = STEPS.indexOf(status);
  const pct = status === 'RESOLVED' ? 1 : cur / (STEPS.length - 1);
  const nodes = STEPS.map((s, i) => {
    const done = i < cur || status === 'RESOLVED';
    const current = !done && i === cur;
    const cls = done ? 'done' : (current ? 'current' : '');
    const inner = done ? icon('check', 14) : i + 1;
    return `<div class="step ${cls}"><div class="dot">${inner}</div><span>${STEP_LABEL[s]}</span></div>`;
  }).join('');
  return `<div class="stepper"><div class="track"></div><div class="fill" style="width:calc((100% - 30px) * ${pct})"></div>${nodes}</div>`;
}

function toast(message, type = 'info') {
  const el = document.createElement('div');
  el.className = `toast ${type}`;
  el.textContent = message;
  $('toasts').appendChild(el);
  setTimeout(() => el.remove(), 3800);
}
function setBusy(btn, busy) {
  btn.disabled = busy;
  btn.classList.toggle('loading', busy);
}
function showAlert(el, message) {
  el.textContent = message;
  el.classList.add('show');
}
function hideAlert(el) {
  el.classList.remove('show');
}

async function api(path, options = {}) {
  const headers = { 'Content-Type': 'application/json' };
  if (token) headers['Authorization'] = 'Bearer ' + token;

  let res;
  try {
    res = await fetch(BASE + path, { ...options, headers });
  } catch (e) {
    throw new Error('Cannot reach the server. Check that the app is still running.');
  }
  if (res.status === 204) return null;

  const data = await res.json().catch(() => ({}));
  if (res.status === 401 && path !== '/login' && token) {
    setToken(null);
    toast('Your session has expired. Please sign in again.', 'error');
    throw new Error('Your session has expired. Please sign in again.');
  }
  if (!res.ok) throw new Error(data.message || `Request failed (${res.status}).`);
  return data;
}

// ---------- Theme ----------

function applyTheme(theme) {
  document.documentElement.dataset.theme = theme;
  localStorage.setItem('hc_theme', theme);
  $('themeBtn').innerHTML = icon(theme === 'dark' ? 'sun' : 'moon', 18);
}
applyTheme(localStorage.getItem('hc_theme') ||
  (matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light'));
$('themeBtn').addEventListener('click', () =>
  applyTheme(document.documentElement.dataset.theme === 'dark' ? 'light' : 'dark'));

// ---------- Mode and auth ----------

function setMode(mode) {
  $('studentView').classList.toggle('hidden', mode !== 'student');
  $('wardenView').classList.toggle('hidden', mode !== 'warden');
  document.querySelectorAll('.mode').forEach(b => b.classList.toggle('active', b.dataset.mode === mode));
  if (mode === 'student') {
    renderFeed();
  }
  renderWardenState();
}
document.querySelectorAll('.mode').forEach(b => b.addEventListener('click', () => setMode(b.dataset.mode)));

function setToken(value) {
  token = value;
  if (value) sessionStorage.setItem('wardenToken', value);
  else sessionStorage.removeItem('wardenToken');
  renderWardenState();
}

function renderWardenState() {
  const loggedIn = !!token;
  const onWarden = !$('wardenView').classList.contains('hidden');
  $('loginPanel').classList.toggle('hidden', loggedIn);
  $('console').classList.toggle('hidden', !loggedIn);
  $('logoutBtn').classList.toggle('hidden', !(loggedIn && onWarden));
  clearInterval(refreshTimer);
  if (loggedIn && onWarden) {
    loadComplaints();
    refreshTimer = setInterval(() => loadComplaints(true), 20000);
  } else if (!loggedIn) {
    complaints = [];
    loaded = false;
    closeDrawer();
  }
}

$('loginForm').addEventListener('submit', async e => {
  e.preventDefault();
  const alertEl = $('loginAlert');
  hideAlert(alertEl);
  const username = $('loginUser').value.trim();
  const password = $('loginPass').value;
  if (!username || !password) {
    showAlert(alertEl, 'Enter your username and password.');
    return;
  }
  const btn = $('loginBtn');
  setBusy(btn, true);
  try {
    const data = await api('/login', { method: 'POST', body: JSON.stringify({ username, password }) });
    $('loginPass').value = '';
    setToken(data.token);
    toast('Signed in', 'success');
  } catch (err) {
    showAlert(alertEl, err.message);
    $('loginPass').value = '';
    $('loginPass').focus();
  } finally {
    setBusy(btn, false);
  }
});

$('logoutBtn').addEventListener('click', async () => {
  try { await api('/logout', { method: 'POST' }); } catch (e) { /* local session is cleared anyway */ }
  setToken(null);
  toast('Signed out');
});

// ---------- Student: form ----------

function setErr(id, message) {
  const field = $(id);
  if (field) field.classList.toggle('invalid', !!message);
  const err = $(id + '-err');
  if (err) err.textContent = message || '';
}

function readForm() {
  const category = document.querySelector('input[name="category"]:checked');
  const priority = document.querySelector('input[name="priority"]:checked');
  return {
    studentName: $('studentName').value,
    roomNumber: $('roomNumber').value,
    category: category ? category.value : '',
    priority: priority ? priority.value : 'MEDIUM',
    description: $('description').value
  };
}

function validate() {
  const v = readForm();
  v.studentName = v.studentName.trim();
  v.roomNumber = v.roomNumber.trim();
  v.description = v.description.trim();

  const errors = {
    studentName: v.studentName ? '' : 'Please enter your name.',
    roomNumber: v.roomNumber ? '' : 'Please enter your room number.',
    category: v.category ? '' : 'Choose the category that fits best.',
    description: v.description.length >= 10 ? '' : 'Describe the problem in at least 10 characters.'
  };
  ['studentName', 'roomNumber', 'category', 'description'].forEach(id => setErr(id, errors[id]));
  $('category').classList.toggle('invalid', !!errors.category);

  const first = ['studentName', 'roomNumber', 'category', 'description'].find(id => errors[id]);
  if (first) {
    const target = first === 'category' ? document.querySelector('input[name="category"]') : $(first);
    target.focus();
    return null;
  }
  return v;
}

function saveDraft() {
  localStorage.setItem('hc_draft', JSON.stringify(readForm()));
  $('draftNote').textContent = 'Draft saved';
}
function loadDraft() {
  try {
    const d = JSON.parse(localStorage.getItem('hc_draft') || 'null');
    if (!d) return;
    $('studentName').value = d.studentName || '';
    $('roomNumber').value = d.roomNumber || '';
    $('description').value = d.description || '';
    if (d.category) {
      const r = document.querySelector(`input[name="category"][value="${d.category}"]`);
      if (r) r.checked = true;
    }
    if (d.priority) {
      const p = document.querySelector(`input[name="priority"][value="${d.priority}"]`);
      if (p) p.checked = true;
    }
    $('count').textContent = `${$('description').value.length} / 1000`;
    $('draftNote').textContent = 'Draft restored';
  } catch (e) { /* ignore a corrupt draft */ }
}

function queueDraftSave() {
  clearTimeout(draftTimer);
  draftTimer = setTimeout(saveDraft, 500);
}
$('complaintForm').addEventListener('input', queueDraftSave);
$('complaintForm').addEventListener('change', queueDraftSave);
$('description').addEventListener('input', () => {
  $('count').textContent = `${$('description').value.length} / 1000`;
  setErr('description', '');
});
['studentName', 'roomNumber'].forEach(id => $(id).addEventListener('input', () => setErr(id, '')));
document.querySelectorAll('input[name="category"]').forEach(r => r.addEventListener('change', () => {
  setErr('category', '');
  $('category').classList.remove('invalid');
}));

function resetForm() {
  $('complaintForm').reset();
  $('count').textContent = '0 / 1000';
  ['studentName', 'roomNumber', 'category', 'description'].forEach(id => setErr(id, ''));
  $('category').classList.remove('invalid');
  $('draftNote').textContent = '';
  localStorage.removeItem('hc_draft');
}

function myIds() {
  try { return JSON.parse(localStorage.getItem('hc_my_ids') || '[]'); } catch (e) { return []; }
}
function rememberId(id) {
  const ids = [id, ...myIds().filter(x => x !== id)].slice(0, 20);
  localStorage.setItem('hc_my_ids', JSON.stringify(ids));
}

function showSuccess(c) {
  $('sTicket').textContent = '#' + c.id;
  $('sStatus').textContent = STATUS[c.status];
  $('sStatus').className = `badge st-${c.status}`;
  $('formCard').classList.add('hidden');
  const panel = $('successPanel');
  panel.dataset.id = c.id;
  panel.classList.remove('hidden');
  panel.scrollIntoView({ behavior: 'smooth', block: 'center' });
}

$('complaintForm').addEventListener('submit', async e => {
  e.preventDefault();
  hideAlert($('formAlert'));
  const values = validate();
  if (!values) return;

  const btn = $('submitBtn');
  setBusy(btn, true);
  try {
    const c = await api('/complaints', { method: 'POST', body: JSON.stringify(values) });
    rememberId(c.id);
    resetForm();
    showSuccess(c);
    renderFeed();
    toast('Complaint submitted', 'success');
  } catch (err) {
    showAlert($('formAlert'), err.message);
  } finally {
    setBusy(btn, false);
  }
});

$('clearBtn').addEventListener('click', resetForm);

$('copyBtn').addEventListener('click', async () => {
  try {
    await navigator.clipboard.writeText(String($('successPanel').dataset.id));
    toast('Complaint ID copied', 'success');
  } catch (e) {
    toast('Copy is not available. Please note the ID manually.', 'error');
  }
});
$('sTrack').addEventListener('click', () => openTrack($('successPanel').dataset.id));
$('sNew').addEventListener('click', () => {
  $('successPanel').classList.add('hidden');
  $('formCard').classList.remove('hidden');
  $('studentName').focus();
});

// ---------- Student: track ----------

function renderTrack(c) {
  return `
    ${stepper(c.status)}
    <div class="detail">
      <dl>
        <dt>Complaint</dt><dd>#${c.id} ${statusBadge(c.status)}</dd>
        <dt>Category</dt><dd>${catChip(c.category)}</dd>
        <dt>Priority</dt><dd>${prioBadge(c.priority)}</dd>
        <dt>Room</dt><dd>${esc(c.roomNumber)}</dd>
        <dt>Description</dt><dd>${esc(c.description)}</dd>
        <dt>Submitted</dt><dd>${fmt(c.createdAt)}</dd>
        <dt>Last update</dt><dd>${fmt(c.updatedAt)} (<span data-ago="${esc(c.updatedAt)}">${ago(c.updatedAt)}</span>)</dd>
      </dl>
    </div>
    <div class="remarks">
      <b>${icon('message', 14)} Warden remarks</b>
      ${c.adminRemarks ? esc(c.adminRemarks) : '<span class="muted">No remarks yet.</span>'}
    </div>`;
}

async function track(id) {
  const raw = String(id ?? $('trackId').value).trim();
  const alertEl = $('trackAlert');
  const out = $('trackResult');
  hideAlert(alertEl);
  out.innerHTML = '';

  if (!raw || Number(raw) < 1) {
    showAlert(alertEl, 'Enter a valid complaint ID.');
    return;
  }
  $('trackId').value = raw;
  setBusy($('trackBtn'), true);
  try {
    const c = await api(`/complaints/${encodeURIComponent(raw)}`);
    out.innerHTML = renderTrack(c);
  } catch (err) {
    showAlert(alertEl, err.message);
  } finally {
    setBusy($('trackBtn'), false);
  }
}
function openTrack(id) {
  $('trackId').value = id;
  track(id);
  $('trackId').scrollIntoView({ behavior: 'smooth', block: 'center' });
}
$('trackBtn').addEventListener('click', () => track());
$('trackId').addEventListener('keydown', e => { if (e.key === 'Enter') track(); });

// ---------- Student: complaint list ----------

function feedItemHtml(c, mine) {
  const own = mine.has(c.id);
  return `
    <article class="item noav p-${c.priority} ${own ? 'own' : ''}" data-open="${c.id}" tabindex="0" role="button"
             aria-label="View complaint ${c.id}">
      <div class="item-main">
        <div class="item-title">#${c.id} ${own ? '<span class="you">Yours</span>' : ''}</div>
        <div class="item-meta">${catChip(c.category)} ${prioBadge(c.priority)}</div>
        <div class="item-desc">${esc(c.description)}</div>
      </div>
      <div class="item-right">
        <div class="flags">${statusBadge(c.status)}</div>
        <span class="meta-sm" data-ago="${esc(c.createdAt)}">${ago(c.createdAt)}</span>
      </div>
    </article>`;
}

async function renderFeed() {
  const list = $('allList');
  try {
    const items = await api('/complaints/feed');
    const mine = new Set(myIds());
    $('feedCount').textContent = items.length;
    list.innerHTML = items.length
      ? items.map(c => feedItemHtml(c, mine)).join('')
      : `<div class="empty"><div class="empty-art">${icon('inbox', 28)}</div>
           <strong>No complaints yet</strong><p>Complaints raised in the hostel will appear here.</p></div>`;
  } catch (err) {
    if (!list.children.length) {
      list.innerHTML = `<p class="muted" style="margin:0">${esc(err.message)}</p>`;
    }
  }
}

$('allList').addEventListener('click', e => {
  const item = e.target.closest('[data-open]');
  if (item) openTrack(item.dataset.open);
});
$('allList').addEventListener('keydown', e => {
  const item = e.target.closest('[data-open]');
  if (item && (e.key === 'Enter' || e.key === ' ')) {
    e.preventDefault();
    openTrack(item.dataset.open);
  }
});

// ---------- Warden: data ----------

async function loadComplaints(silent = false) {
  try {
    complaints = await api('/complaints');
    loaded = true;
    lastLoaded = Date.now();
    $('live').classList.remove('off');
    renderWarden();
    updateLive();
    if (openId) refreshDrawer();
  } catch (err) {
    $('live').classList.add('off');
    $('live').textContent = 'Connection lost';
    if (!silent) toast(err.message, 'error');
  }
}

function updateLive() {
  if (lastLoaded) $('live').textContent = 'Live | updated ' + agoText(lastLoaded);
}

// Keeps every "x min ago" label current without reloading the page
function refreshAgo() {
  document.querySelectorAll('[data-ago]').forEach(el => {
    el.textContent = ago(el.dataset.ago);
  });
}
setInterval(refreshAgo, 15000);

// Keeps the student complaint list current
feedTimer = setInterval(() => {
  if (!$('studentView').classList.contains('hidden')) {
    renderFeed();
  }
}, 20000);

// ---------- Warden: rendering ----------

function renderWarden() {
  const count = s => complaints.filter(c => c.status === s).length;
  const attention = complaints.filter(needsAttention).length;
  const overdue = complaints.filter(isOverdue).length;
  const total = complaints.length;
  const resolved = count('RESOLVED');
  const pct = total ? Math.round((resolved / total) * 100) : 0;

  $('n-ALL').textContent = total;
  $('n-ATTENTION').textContent = attention;
  $('n-OPEN').textContent = count('OPEN');
  $('n-IN_PROGRESS').textContent = count('IN_PROGRESS');
  $('n-RESOLVED').textContent = resolved;
  $('k-open').textContent = count('OPEN');
  $('k-prog').textContent = count('IN_PROGRESS');
  $('k-over').textContent = overdue;

  $('ringPct').textContent = pct + '%';
  $('ringFg').setAttribute('stroke-dasharray', `${(pct / 100) * 263.9} 263.9`);
  $('ringText').textContent = total
    ? `${resolved} of ${total} complaints resolved.`
    : 'No complaints yet.';

  if (!loaded) {
    $('list').innerHTML = '<div class="skel skel-card"></div><div class="skel skel-card"></div><div class="skel skel-card"></div>';
    return;
  }

  const q = query.trim().toLowerCase();
  const rows = complaints.filter(c => {
    const inFilter =
      filter === 'ALL' ? true :
      filter === 'ATTENTION' ? needsAttention(c) :
      c.status === filter;
    const haystack = [c.id, c.studentName, c.roomNumber, (CATEGORY[c.category] || {}).label, c.description]
      .join(' ').toLowerCase();
    return inFilter && (!q || haystack.includes(q));
  });

  $('list').innerHTML = rows.length ? rows.map(itemHtml).join('') : emptyHtml();
}

function itemHtml(c) {
  const flags = (isOverdue(c) ? `<span class="overdue">${icon('alert', 12)}Overdue</span>` : '') + statusBadge(c.status);
  return `
    <article class="item p-${c.priority}" data-id="${c.id}" tabindex="0" role="button"
             aria-label="Open complaint ${c.id} from ${esc(c.studentName)}">
      ${avatar(c.studentName)}
      <div class="item-main">
        <div class="item-title">${esc(c.studentName)} <span class="id">#${c.id} | Room ${esc(c.roomNumber)}</span></div>
        <div class="item-meta">${catChip(c.category)} ${prioBadge(c.priority)}</div>
        <div class="item-desc">${esc(c.description)}</div>
      </div>
      <div class="item-right">
        <div class="flags">${flags}</div>
        <span class="meta-sm" data-ago="${esc(c.createdAt)}">${ago(c.createdAt)}</span>
      </div>
    </article>`;
}

function emptyHtml() {
  const none = complaints.length === 0;
  return `<div class="empty">
    <div class="empty-art">${icon(none ? 'check' : 'search', 28)}</div>
    <strong>${none ? 'All clear' : 'Nothing matches this view'}</strong>
    <p>${none ? 'No complaints have been submitted yet.' : 'Try another filter or search term.'}</p>
  </div>`;
}

$('list').addEventListener('click', e => {
  const item = e.target.closest('.item');
  if (item) openDrawer(Number(item.dataset.id));
});
$('list').addEventListener('keydown', e => {
  const item = e.target.closest('.item');
  if (item && (e.key === 'Enter' || e.key === ' ')) {
    e.preventDefault();
    openDrawer(Number(item.dataset.id));
  }
});

$('search').addEventListener('input', e => {
  query = e.target.value;
  renderWarden();
});

document.querySelectorAll('.nav-item').forEach(btn => btn.addEventListener('click', () => {
  filter = btn.dataset.filter;
  document.querySelectorAll('.nav-item').forEach(b => b.classList.toggle('active', b === btn));
  renderWarden();
}));

// ---------- Warden: drawer ----------

function openDrawer(id) {
  openId = id;
  fillDrawer(id, true);
  $('drawer').classList.add('open');
  $('drawer').setAttribute('aria-hidden', 'false');
  $('backdrop').classList.add('show');
  $('drRemarks').focus();
}

function fillDrawer(id, resetInputs) {
  const c = complaints.find(x => x.id === id);
  if (!c) return;
  $('drHead').innerHTML = `${avatar(c.studentName)}
    <div><h3 id="drTitle">${esc(c.studentName)}</h3>
    <p class="sub">Complaint #${c.id} | Room ${esc(c.roomNumber)}</p></div>`;
  $('drStepper').innerHTML = stepper(c.status);
  $('drDetails').innerHTML = `
    <dt>Category</dt><dd>${catChip(c.category)}</dd>
    <dt>Priority</dt><dd>${prioBadge(c.priority)}</dd>
    <dt>Submitted</dt><dd>${fmt(c.createdAt)} (${ago(c.createdAt)})</dd>
    <dt>Last update</dt><dd>${fmt(c.updatedAt)}</dd>
    <dt>Description</dt><dd>${esc(c.description)}</dd>`;
  if (resetInputs) {
    document.querySelector(`input[name="drStatus"][value="${c.status}"]`).checked = true;
    $('drRemarks').value = c.adminRemarks || '';
    $('drCount').textContent = `${$('drRemarks').value.length} / 1000`;
    hideAlert($('drAlert'));
    disarmDelete();
  }
}

function refreshDrawer() {
  const c = complaints.find(x => x.id === openId);
  if (!c) { closeDrawer(); return; }
  $('drStepper').innerHTML = stepper(c.status);
}

function closeDrawer() {
  openId = null;
  $('drawer').classList.remove('open');
  $('drawer').setAttribute('aria-hidden', 'true');
  $('backdrop').classList.remove('show');
  disarmDelete();
}

$('drClose').addEventListener('click', closeDrawer);
$('backdrop').addEventListener('click', closeDrawer);

$('drRemarks').addEventListener('input', () => {
  $('drCount').textContent = `${$('drRemarks').value.length} / 1000`;
});

$('drSave').addEventListener('click', async () => {
  if (!openId) return;
  const status = document.querySelector('input[name="drStatus"]:checked').value;
  const remarks = $('drRemarks').value.trim();
  const btn = $('drSave');
  setBusy(btn, true);
  hideAlert($('drAlert'));
  try {
    await api(`/complaints/${openId}/status`, {
      method: 'PATCH',
      body: JSON.stringify({ status, adminRemarks: remarks })
    });
    toast(`Complaint #${openId} updated`, 'success');
    closeDrawer();
    loadComplaints();
  } catch (err) {
    showAlert($('drAlert'), err.message);
  } finally {
    setBusy(btn, false);
  }
});

function disarmDelete() {
  clearTimeout(armTimer);
  const btn = $('dDelete');
  delete btn.dataset.armed;
  btn.classList.remove('danger');
  btn.classList.add('danger-ghost');
  btn.innerHTML = `${icon('trash', 16)}<span>Delete complaint</span>`;
}

$('dDelete').addEventListener('click', async () => {
  const btn = $('dDelete');
  if (!btn.dataset.armed) {
    btn.dataset.armed = '1';
    btn.classList.remove('danger-ghost');
    btn.classList.add('danger');
    btn.innerHTML = `${icon('alert', 16)}<span>Click again to confirm</span>`;
    armTimer = setTimeout(disarmDelete, 4000);
    return;
  }
  clearTimeout(armTimer);
  setBusy(btn, true);
  try {
    await api(`/complaints/${openId}`, { method: 'DELETE' });
    toast('Complaint deleted', 'success');
    closeDrawer();
    loadComplaints();
  } catch (err) {
    toast(err.message, 'error');
  } finally {
    setBusy(btn, false);
  }
});

// ---------- Keyboard ----------

document.addEventListener('keydown', e => {
  if (e.key === 'Escape') closeDrawer();
  const typing = /INPUT|TEXTAREA|SELECT/.test(document.activeElement.tagName);
  if (e.key === '/' && !typing && token && !$('wardenView').classList.contains('hidden')) {
    e.preventDefault();
    $('search').focus();
  }
});

// ---------- Init ----------

loadDraft();
renderFeed();
renderWardenState();
setInterval(() => { if (token && lastLoaded) updateLive(); }, 15000);
</script>
</body>
</html>
""";

    static final String PAGE = String.join("", PAGE_HTML, PAGE_JS);
}
