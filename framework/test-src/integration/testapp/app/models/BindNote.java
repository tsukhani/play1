package models;

import jakarta.persistence.Entity;

import play.data.binding.Bindable;
import play.db.jpa.Model;

/**
 * PF-271 fixture for {@link integration.BindableFunctionalTest}'s DEV warning case, and only for
 * it: a DEV warning names a field once per JVM, so a class another case binds could have been
 * named already.
 */
@Entity
public class BindNote extends Model {
    @Bindable public String text;
    public String secret;
}
