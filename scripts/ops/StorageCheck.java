import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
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
