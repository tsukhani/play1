package play;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Properties;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import play.exceptions.ConfigurationException;

/**
 * PF-271: the framework declares {@code play.data.binding.requireBindable}, so a start refuses any
 * value but {@code true} and {@code false}: {@code play.data.binding.BindableFields} reads anything
 * but true as off, so a mistyped true would leave every field bindable without a word.
 */
public class RequireBindableRequirementTest {

    private Properties savedConfiguration;

    @BeforeEach
    public void setUp() {
        savedConfiguration = Play.configuration;
        Play.configuration = new Properties();
        ConfigRequirements.reset();
    }

    @AfterEach
    public void tearDown() {
        Play.configuration = savedConfiguration;
        ConfigRequirements.reset();
    }

    @Test
    public void acceptsTrueAndFalseInAnyLetterCaseOrNoValue() {
        assertThatCode(ConfigRequirements::check).as("not set").doesNotThrowAnyException();
        for (String value : new String[] {"true", "false", "TRUE", " False ", ""}) {
            Play.configuration.setProperty("play.data.binding.requireBindable", value);
            assertThatCode(ConfigRequirements::check).as("[%s]", value).doesNotThrowAnyException();
        }
    }

    @Test
    public void refusesAnyOtherValue() {
        Play.configuration.setProperty("play.data.binding.requireBindable", "yes");
        assertThatThrownBy(ConfigRequirements::check)
                .isInstanceOf(ConfigurationException.class)
                .hasMessageContaining("play.data.binding.requireBindable (declared by Play framework) is \"yes\", which is not an"
                        + " allowed value. Set it to one of: true, false.");
    }
}
