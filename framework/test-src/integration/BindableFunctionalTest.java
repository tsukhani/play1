package integration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import play.Play;
import play.data.binding.BindableFields;
import play.db.jpa.JPA;
import play.libs.F;
import play.test.Fixtures;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PF-271: an entity bound from a real form post, with {@code play.data.binding.requireBindable}
 * true and unset. Only a booted application shows the JPA paths: {@code JPAPlugin.bind} picking
 * the row by its key, {@code GenericModel.edit} binding relations and the row they point at, and
 * {@code Fixtures} binding YAML through the same binder. The fixtures are
 * {@code testapp/app/models/BindUser} and {@code BindTeam}, whose fields say what a request may set.
 */
@ExtendWith(IntegrationTestExtension.class)
public class BindableFunctionalTest {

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

    @AfterEach
    void keyUnset() {
        Play.configuration.remove(BindableFields.KEY);
    }

    @Test
    void withTheKeyOnACreatedRowTakesOnlyItsBindableFieldsAndNoIdFromTheRequest() throws Throwable {
        Play.configuration.setProperty(BindableFields.KEY, "true");
        String body = post("user.id=999&user.name=Ann&user.role=admin");
        assertTrue(body.contains(";name=Ann;role=null;"), body);
        long id = Long.parseLong(body.substring("id=".length(), body.indexOf(';')));
        assertNotEquals(999L, id, body);

        Object[] row = row(id);
        assertEquals("Ann", row[0]);
        assertNull(row[1]);
    }

    @Test
    void withTheKeyOnTheKeyStillPicksTheRowAndOnlyBindableFieldsChange() throws Throwable {
        Play.configuration.setProperty(BindableFields.KEY, "true");
        String body = post("user.id=900101&user.name=New&user.role=admin");
        assertTrue(body.startsWith("id=900101;name=New;role=user;"), body);

        Object[] row = row(900101L);
        assertEquals("New", row[0]);
        assertEquals("user", row[1]);
    }

    @Test
    void withTheKeyOnOnlyABindableRelationIsSetAndTheRowItLoadsFollowsItsOwnClass() throws Throwable {
        Play.configuration.setProperty(BindableFields.KEY, "true");
        String body = post("user.id=900101&user.team.id=900001&user.team.label=Renamed&user.team.locked=true"
                + "&user.adminTeam.id=900002");
        assertTrue(body.endsWith(";team=900001;teamLabel=Renamed;teamLocked=false;adminTeam=null"), body);

        Object[] row = row(900101L);
        assertEquals(900001L, ((Number) row[2]).longValue());
        assertNull(row[3]);
    }

    @Test
    void withTheKeyUnsetEveryFieldAndRelationIsBoundAsBefore() throws Throwable {
        String body = post("user.id=900101&user.role=admin&user.adminTeam.id=900002&user.team.id=900001&user.team.locked=true");
        assertTrue(body.contains(";role=admin;team=900001;"), body);
        assertTrue(body.endsWith(";teamLocked=true;adminTeam=900002"), body);

        Object[] row = row(900101L);
        assertEquals("admin", row[1]);
        assertEquals(900002L, ((Number) row[3]).longValue());
    }

    @Test
    void fixturesSetEveryFieldWithTheKeyOn() throws Throwable {
        Play.configuration.setProperty(BindableFields.KEY, "true");
        inTransaction(() -> {
            Fixtures.loadModels("bindable-users.yml");
            return null;
        });
        Object role = inTransaction(() -> JPA.em()
                .createNativeQuery("select role from BindUser where name = 'Fixture'")
                .getSingleResult());
        assertEquals("admin", role);
    }

    @Test
    void inDevARefusedFieldIsNamedOnceAndTheKeyThatPickedTheRowIsNot() throws Throwable {
        Play.configuration.setProperty(BindableFields.KEY, "true");
        inTransaction(() -> {
            Fixtures.executeSQL("delete from BindNote; insert into BindNote (id, text, secret) values (900201, 'old', 'kept')");
            return null;
        });
        List<String> warnings = new ArrayList<>();
        AbstractAppender appender = new AbstractAppender("PF-271", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel().isMoreSpecificThan(Level.WARN)) {
                    warnings.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        appender.start();
        org.apache.logging.log4j.core.Logger play = (org.apache.logging.log4j.core.Logger) LogManager.getLogger("play");
        play.addAppender(appender);
        String first;
        String second;
        try {
            first = post("/binding/note", "note.id=900201&note.text=new&note.secret=stolen");
            second = post("/binding/note", "note.id=900201&note.text=newer&note.secret=stolen+again");
        } finally {
            play.removeAppender(appender);
            appender.stop();
        }
        assertEquals("id=900201;text=new;secret=kept", first);
        assertEquals("id=900201;text=newer;secret=kept", second);
        // The key picked the row, so it is no refused field: a warning naming it would tell an
        // application to mark its id @Bindable, which would let a request choose a new row's id.
        List<String> named = warnings.stream().filter(w -> w.contains("models.BindNote.")).toList();
        assertEquals(1, named.size(), warnings.toString());
        assertTrue(named.get(0).startsWith("Request parameter note.secret was not bound: models.BindNote.secret is not @Bindable"),
                named.get(0));
    }

    private static String post(String form) throws Exception {
        return post("/binding/user", form);
    }

    private static String post(String path, String form) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(BASE + path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build();
        HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return response.body();
    }

    /** The name, role, team and adminTeam columns of a BindUser row, as stored. */
    private static Object[] row(long id) throws Throwable {
        return inTransaction(() -> (Object[]) JPA.em()
                .createNativeQuery("select name, role, team_id, adminTeam_id from BindUser where id = ?1")
                .setParameter(1, id)
                .getSingleResult());
    }

    private static <T> T inTransaction(F.Function0<T> block) throws Throwable {
        return JPA.withTransaction(JPA.DEFAULT, false, block);
    }
}
