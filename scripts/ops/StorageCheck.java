import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.HexFormat;
import java.util.Properties;
import java.util.UUID;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

class StorageCheck {
    private static final Properties env = new Properties();
    private static final String BUCKET = "takeone-assets";
    private static final URI ENDPOINT = URI.create("http://192.168.1.102:9000");
    private static final Duration TTL = Duration.ofMinutes(2);
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    private static String setting(String key) {
        return env.getProperty("TOONFLOW_" + key);
    }

    public static void main(String[] args) {
        try (var reader = Files.newBufferedReader(Path.of(".env.local"))) {
            env.load(reader);
            if (!BUCKET.equals(setting("STORAGE_BUCKET")) || !ENDPOINT.equals(URI.create(setting("STORAGE_ENDPOINT")))) {
                throw new IllegalStateException();
            }
            var credentials = StaticCredentialsProvider.create(AwsBasicCredentials.create(
                    setting("STORAGE_ACCESS_KEY"), setting("STORAGE_SECRET_KEY")));
            try (var storage = S3Client.builder().endpointOverride(ENDPOINT).credentialsProvider(credentials)
                    .region(Region.US_EAST_1).forcePathStyle(true).build();
                 var signer = S3Presigner.builder().endpointOverride(ENDPOINT).credentialsProvider(credentials)
                    .region(Region.US_EAST_1).serviceConfiguration(S3Configuration.builder()
                            .pathStyleAccessEnabled(true).build()).build()) {
                if (args[0].equals("data")) {
                    audit(storage);
                    return;
                }
                if (!args[0].equals("verify")) throw new IllegalArgumentException();
                probe(storage, signer, ENDPOINT.toString());
                probe(storage, signer, args[1]);
            }
        } catch (Exception error) {
            // Exception messages may include signed URLs.
            System.out.println("Storage check failed: " + error.getClass().getSimpleName());
            System.exit(1);
        }
    }

    private static void audit(S3Client storage) throws Exception {
        String url = "jdbc:postgresql://192.168.1.102:5432/TakeOne";
        if (!url.equals(setting("DB_URL"))) throw new IllegalStateException();
        try (var db = DriverManager.getConnection(url, setting("DB_USERNAME"), setting("DB_PASSWORD"))) {
            db.setReadOnly(true);
            db.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            db.setAutoCommit(false);
            try (var statement = db.createStatement()) {
                statement.execute("set local search_path = pg_catalog, public");
                try (var counts = statement.executeQuery("""
                        select (select count(*) from sys_user), (select count(*) from workspace_project),
                               (select count(*) from workspace_file), (select count(*) from workspace_file_revision),
                               (select count(*) from asset_item),
                               exists(select from sys_user where role='admin' and status='active')
                        """)) {
                    counts.next();
                    System.out.printf("users=%d projects=%d files=%d revisions=%d assets=%d%n",
                            counts.getLong(1), counts.getLong(2), counts.getLong(3), counts.getLong(4), counts.getLong(5));
                    if (!counts.getBoolean(6)) throw new IllegalStateException("admin");
                }
                try (var broken = statement.executeQuery("""
                        select count(*) from (
                          select 1 from workspace_project p where not exists (
                            select from workspace_project_member m join sys_user u on u.id=m.user_id
                            where m.project_id=p.id and m.user_id=p.owner_user_id and m.role='owner')
                          union all select 1 from workspace_project_member m
                            left join workspace_project p on p.id=m.project_id left join sys_user u on u.id=m.user_id
                            where p.id is null or u.id is null or (m.role='owner' and p.owner_user_id<>m.user_id)
                          union all select 1 from workspace_file f
                            left join workspace_project p on p.id=f.project_id
                            left join sys_user c on c.id=f.created_by left join sys_user u on u.id=f.updated_by
                            where p.id is null or c.id is null or u.id is null
                          union all select 1 from workspace_file_revision r
                            left join workspace_file f on f.id=r.file_id and f.project_id=r.project_id
                            left join sys_user u on u.id=r.created_by where f.id is null or u.id is null
                          union all select 1 from asset_item a
                            left join workspace_project p on p.id=a.project_id left join sys_user u on u.id=a.owner_user_id
                            where (a.scope='personal' and u.id is null) or (a.scope='project' and p.id is null)
                        ) errors
                        """)) {
                    broken.next();
                    System.out.println("broken references=" + broken.getLong(1));
                    if (broken.getLong(1) != 0) throw new IllegalStateException();
                }
                int checked = 0;
                try (var rows = statement.executeQuery("""
                        select object_key,sha256,size_bytes from workspace_file
                        union select object_key,sha256,size_bytes from workspace_file_revision
                        union select object_key,sha256,size_bytes from asset_item
                        """)) {
                    while (rows.next()) {
                        String key = rows.getString(1);
                        try (var data = storage.getObject(x -> x.bucket(BUCKET).key(key))) {
                            var digest = MessageDigest.getInstance("SHA-256");
                            long bytes = data.transferTo(new DigestOutputStream(OutputStream.nullOutputStream(), digest));
                            if (bytes != rows.getLong(3) || !HexFormat.of().formatHex(digest.digest())
                                    .equalsIgnoreCase(rows.getString(2))) throw new IllegalStateException();
                            checked++;
                        }
                    }
                }
                System.out.println("SHA-256 and size verified=" + checked);
                try (var rows = statement.executeQuery("""
                        select thumbnail_key from asset_item where thumbnail_key is not null
                        union select preview_key from asset_item where preview_key is not null
                        """)) {
                    int derivatives = 0;
                    while (rows.next()) {
                        String key = rows.getString(1);
                        storage.headObject(x -> x.bucket(BUCKET).key(key));
                        derivatives++;
                    }
                    System.out.println("derivatives present=" + derivatives);
                }
            } finally {
                db.rollback();
            }
        }
    }

    private static void probe(S3Client storage, S3Presigner signer, String origin) throws Exception {
        var id = UUID.randomUUID();
        String stage = "staging/1/" + id + "/original";
        String asset = "assets/users/1/" + id + "/v1/original";
        String body = "TakeOne-probe-" + id;
        var put = signer.presignPutObject(b -> b.signatureDuration(TTL).putObjectRequest(x ->
                x.bucket(BUCKET).key(stage).contentLength((long) body.length()).contentType("text/plain")));
        var get = signer.presignGetObject(b -> b.signatureDuration(TTL).getObjectRequest(x ->
                x.bucket(BUCKET).key(asset)));
        try {
            check(HttpRequest.newBuilder(URI.create(origin + put.url().getFile())).header("Content-Type", "text/plain")
                    .PUT(HttpRequest.BodyPublishers.ofString(body)), 200, null);
            if (!storage.getObjectAsBytes(x -> x.bucket(BUCKET).key(stage)).asUtf8String().equals(body)) {
                throw new IllegalStateException();
            }
            storage.putObject(x -> x.bucket(BUCKET).key(asset).contentType("text/plain"), RequestBody.fromString(body));
            check(HttpRequest.newBuilder(URI.create(origin + get.url().getFile())), 200, body);
            if (origin.startsWith("https://")) {
                check(HttpRequest.newBuilder(URI.create(origin + get.url().getPath())), 403, null);
                check(HttpRequest.newBuilder(URI.create(origin + put.url().getFile())), 403, null);
                check(HttpRequest.newBuilder(URI.create(origin + get.url().getFile() + "&tampered=1")), 403, null);
            }
        } finally {
            try {
                storage.deleteObject(x -> x.bucket(BUCKET).key(stage));
            } finally {
                storage.deleteObject(x -> x.bucket(BUCKET).key(asset));
            }
        }
        System.out.println(origin + " signed GET/PUT OK, probes removed");
    }

    private static void check(HttpRequest.Builder request, int status, String body) throws Exception {
        var result = HTTP.send(request.timeout(Duration.ofSeconds(20)).build(), HttpResponse.BodyHandlers.ofString());
        if (result.statusCode() != status || body != null && !body.equals(result.body())) {
            System.out.println("Expected " + status + ", got " + result.statusCode());
            throw new IllegalStateException();
        }
    }
}
