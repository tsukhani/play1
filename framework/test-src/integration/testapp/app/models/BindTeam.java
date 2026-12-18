package models;

import jakarta.persistence.Entity;

import play.data.binding.Bindable;
import play.db.jpa.Model;

/**
 * PF-271 fixture for {@link integration.BindableFunctionalTest}: the row a {@link BindUser}'s
 * relations point at, with one field a request may set and one it may not.
 */
@Entity
public class BindTeam extends Model {
    @Bindable public String label;
    public boolean locked;
}
