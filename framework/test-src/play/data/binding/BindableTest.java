package play.data.binding;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import play.Logger;
import play.Play;
import play.PlayBuilder;
import play.data.validation.ValidationBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PF-271: with {@code play.data.binding.requireBindable} true, binding sets only what is marked
 * {@link Bindable}; with it false or unset, binding is what it was. Also covers what already
 * refused a property and had no test: the reserved names and {@code play.data.binding.deniedFields}.
 */
public class BindableTest {

    public static class Account {
        @Bindable public String name;
        public String role;
        public boolean admin;
    }

    public static class WithSetters {
        String nickname;
        String email;
        String phone;

        @Bindable
        public void setNickname(String nickname) {
            this.nickname = nickname;
        }

        public void setEmail(String email) {
            this.email = email;
        }

        public void setPhone(String phone) {
            this.phone = phone;
        }
    }

    /** A setter without the annotation for a field that has it: the field's annotation counts. */
    public static class FieldMarkedSetterNot {
        @Bindable public String city;

        public void setCity(String city) {
            this.city = city;
        }
    }

    public static class Base {
        public String inherited;
    }

    @Bindable
    public static class Form extends Base {
        public String title;
        String body;

        public void setBody(String body) {
            this.body = body;
        }
    }

    public static class Guarded {
        @Bindable @NoBinding public String locked;
        @Bindable public String secret;
        @Bindable public String open;
    }

    public static class Address {
        @Bindable public String city;
        public String zip;
    }

    public static class Person {
        @Bindable public Address home;
        public Address billing;
    }

    public static class Reserved {
        public String module;
        public String secret;
        public String plain;
    }

    public static class Warned {
        public String role;
        @Bindable public String name;
    }

    public static class Quiet {
        public String role;
    }

    public static class WarnedBase {
        public String level;
    }

    public static class WarnedChild extends WarnedBase {
    }

    private Play.Mode previousMode;

    @BeforeEach
    public void setUp() {
        previousMode = Play.mode;
        new PlayBuilder().build();
        ValidationBuilder.build();
    }

    @AfterEach
    public void tearDown() {
        Play.mode = previousMode;
    }

    private static void requireBindable(String value) {
        Play.configuration.setProperty(BindableFields.KEY, value);
    }

    /** Binds {@code a.<key>=<value>} pairs onto the bean, as an action's parameter named a. */
    private static <T> T bind(T bean, String... keysAndValues) {
        Map<String, String[]> params = new HashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            params.put("a." + keysAndValues[i], new String[] {keysAndValues[i + 1]});
        }
        Binder.bindBean(RootParamNode.convert(params).getChild("a"), bean, null);
        return bean;
    }

    @Test
    public void withTheKeyUnsetEveryPublicFieldIsBoundAsBefore() {
        Account a = bind(new Account(), "name", "Ann", "role", "admin", "admin", "true");
        assertThat(a.name).isEqualTo("Ann");
        assertThat(a.role).isEqualTo("admin");
        assertThat(a.admin).isTrue();
    }

    @Test
    public void withTheKeyFalseEveryPublicFieldIsBoundAsBefore() {
        requireBindable("false");
        Account a = bind(new Account(), "name", "Ann", "role", "admin", "admin", "true");
        assertThat(a.role).isEqualTo("admin");
        assertThat(a.admin).isTrue();
    }

    @Test
    public void withTheKeyTrueOnlyBindableFieldsAreBound() {
        requireBindable("true");
        Account a = new Account();
        a.role = "user";
        bind(a, "name", "Ann", "role", "admin", "admin", "true");
        assertThat(a.name).isEqualTo("Ann");
        assertThat(a.role).isEqualTo("user");
        assertThat(a.admin).isFalse();
    }

    @Test
    public void theKeyIsReadTrimmedAndWithoutRegardToCase() {
        requireBindable(" TRUE\n");
        assertThat(BindableFields.required()).isTrue();
        Account a = bind(new Account(), "role", "admin");
        assertThat(a.role).isNull();
    }

    @Test
    public void aSetterIsBoundWhenItOrItsFieldIsBindable() {
        requireBindable("true");
        WithSetters s = bind(new WithSetters(), "nickname", "Nic", "email", "e@example.com", "phone", "123");
        assertThat(s.nickname).isEqualTo("Nic");
        assertThat(s.email).isNull();
        assertThat(s.phone).isNull();

        FieldMarkedSetterNot f = bind(new FieldMarkedSetterNot(), "city", "Paris");
        assertThat(f.city).isEqualTo("Paris");
    }

    @Test
    public void aBindableClassMakesWhatItDeclaresBindableButNotWhatItInherits() {
        requireBindable("true");
        Form form = bind(new Form(), "title", "Hello", "body", "World", "inherited", "nope");
        assertThat(form.title).isEqualTo("Hello");
        assertThat(form.body).isEqualTo("World");
        assertThat(form.inherited).isNull();
    }

    @Test
    public void noBindingAndDeniedFieldsWinOverBindable() {
        requireBindable("true");
        Play.configuration.setProperty("play.data.binding.deniedFields", "secret");
        Binder.beanwrappers.remove(Guarded.class);
        try {
            Guarded g = bind(new Guarded(), "locked", "x", "secret", "y", "open", "z");
            assertThat(g.locked).isNull();
            assertThat(g.secret).isNull();
            assertThat(g.open).isEqualTo("z");
        } finally {
            Binder.beanwrappers.remove(Guarded.class);
        }
    }

    @Test
    public void reservedNamesAndDeniedFieldsAreNeverBound() {
        Play.configuration.setProperty("play.data.binding.deniedFields", " secret , other ");
        Binder.beanwrappers.remove(Reserved.class);
        try {
            Reserved r = bind(new Reserved(), "module", "m", "secret", "s", "plain", "p");
            assertThat(r.module).isNull();
            assertThat(r.secret).isNull();
            assertThat(r.plain).isEqualTo("p");
        } finally {
            Binder.beanwrappers.remove(Reserved.class);
        }
    }

    @Test
    public void aNestedObjectIsBoundOnlyThroughABindableFieldAndFollowsItsOwnClass() {
        requireBindable("true");
        Person p = bind(new Person(), "home.city", "Oslo", "home.zip", "0150", "billing.city", "Bergen");
        assertThat(p.home).isNotNull();
        assertThat(p.home.city).isEqualTo("Oslo");
        assertThat(p.home.zip).isNull();
        assertThat(p.billing).isNull();
    }

    @Test
    public void trustedBindingSetsEveryFieldAndThenEndsWithoutLeavingTheThreadExempt() {
        requireBindable("true");
        Account a = BindableFields.trusted(() -> BindableFields.trusted(() -> bind(new Account(), "role", "admin")));
        assertThat(a.role).isEqualTo("admin");
        assertThat(BindableFields.required()).isTrue();
        assertThat(bind(new Account(), "role", "admin").role).isNull();
    }

    @Test
    public void devModeWarnsOncePerFieldThatARequestNamedButMayNotSet() {
        requireBindable("true");
        Play.mode = Play.Mode.DEV;
        List<String> warnings = captureWarnings(() -> {
            bind(new Warned(), "role", "admin", "name", "Ann");
            bind(new Warned(), "role", "root");
        });
        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0))
                .contains("a.role")
                .contains(Warned.class.getName() + ".role")
                .contains("@Bindable")
                .contains(BindableFields.KEY);
    }

    @Test
    public void aWarningAboutAnInheritedFieldNamesTheBoundClassAndWhereTheFieldIsDeclared() {
        requireBindable("true");
        Play.mode = Play.Mode.DEV;
        List<String> warnings = captureWarnings(() -> bind(new WarnedChild(), "level", "9"));
        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0)).contains(WarnedChild.class.getName() + ".level (declared in " + WarnedBase.class.getName() + ")");
    }

    @Test
    public void prodModeDoesNotWarn() {
        requireBindable("true");
        Play.mode = Play.Mode.PROD;
        List<String> warnings = captureWarnings(() -> bind(new Quiet(), "role", "admin"));
        assertThat(warnings).isEmpty();
    }

    private static List<String> captureWarnings(Runnable work) {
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
        org.apache.logging.log4j.Logger previousLog4j = Logger.log4j;
        boolean previousRecordCaller = Logger.recordCaller;
        boolean previousForceJuli = Logger.forceJuli;
        Level previousLevel = LogManager.getLogger("play").getLevel();
        org.apache.logging.log4j.core.Logger play = (org.apache.logging.log4j.core.Logger) LogManager.getLogger("play");
        try {
            Logger.log4j = play;
            Logger.recordCaller = false;
            Logger.forceJuli = false;
            Configurator.setLevel("play", Level.WARN);
            play.addAppender(appender);
            work.run();
        } finally {
            play.removeAppender(appender);
            Configurator.setLevel("play", previousLevel);
            Logger.log4j = previousLog4j;
            Logger.recordCaller = previousRecordCaller;
            Logger.forceJuli = previousForceJuli;
            appender.stop();
        }
        return warnings;
    }
}
