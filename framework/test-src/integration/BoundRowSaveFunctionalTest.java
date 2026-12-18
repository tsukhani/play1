package integration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import play.db.jpa.JPA;
import play.libs.F;
import play.test.Fixtures;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * PF-272: what reaches the database of the rows a request's binding loads and changes, which the
 * manual's "Check that the user may change the row" (controllers) relies on. Binding changes them
 * only in memory: Play writes an entity only when the action saves it or a save cascades to it
 * ({@code HibernateInterceptor} and {@code JPABase.saveAndCascade}), so an action that refuses
 * before {@code save()} writes nothing the request bound, and a related row's bound fields are
 * written only through a relation that cascades ALL or PERSIST.
 */
@ExtendWith(IntegrationTestExtension.class)
public class BoundRowSaveFunctionalTest {

    private static final String BASE = "http://127.0.0.1:19080";

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @BeforeAll
    static void startServer() {
        IntegrationServer.ensureStarted();
    }

    @BeforeEach
    void rows() throws Throwable {
        inTransaction(() -> {
            Fixtures.executeSQL("delete from BindUser;"
                    + "delete from BindTeam;"
                    + "insert into BindTeam (id, label, locked) values (900001, 'one', false), (900002, 'two', false);"
                    + "insert into BindUser (id, name, role) values (900101, 'Old', 'user')");
            return null;
        });
    }

    @Test
    void anActionThatRefusesBeforeSavingWritesNothingTheRequestBound() throws Throwable {
        int status = post("/binding/refuse",
                "user.id=900101&user.name=Hacked&user.role=admin&user.team.id=900001&user.team.label=Hacked");
        assertEquals(403, status);

        Object[] user = row("select name, role, team_id from BindUser where id = 900101");
        assertEquals("Old", user[0]);
        assertEquals("user", user[1]);
        assertNull(user[2]);
        assertEquals("one", value("select label from BindTeam where id = 900001"));
    }

    @Test
    void savingTheRowWritesNothingBoundOntoARelatedRowWithoutCascade() throws Throwable {
        assertEquals(200, post("/binding/user", "user.id=900101&user.team.id=900001&user.team.label=Renamed"));

        assertEquals(900001L, ((Number) value("select team_id from BindUser where id = 900101")).longValue());
        assertEquals("one", value("select label from BindTeam where id = 900001"));
    }

    @Test
    void savingTheRowWritesWhatWasBoundOntoARelatedRowWhoseRelationCascadesPersist() throws Throwable {
        assertEquals(200, post("/binding/user", "user.id=900101&user.homeTeam.id=900002&user.homeTeam.label=Renamed"));

        assertEquals(900002L, ((Number) value("select homeTeam_id from BindUser where id = 900101")).longValue());
        assertEquals("Renamed", value("select label from BindTeam where id = 900002"));
    }

    private static int post(String path, String form) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(BASE + path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private static Object[] row(String sql) throws Throwable {
        return inTransaction(() -> (Object[]) JPA.em().createNativeQuery(sql).getSingleResult());
    }

    private static Object value(String sql) throws Throwable {
        return inTransaction(() -> JPA.em().createNativeQuery(sql).getSingleResult());
    }

    private static <T> T inTransaction(F.Function0<T> block) throws Throwable {
        return JPA.withTransaction(JPA.DEFAULT, false, block);
    }
}
