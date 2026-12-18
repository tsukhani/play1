package models;

import jakarta.persistence.Entity;
import jakarta.persistence.ManyToOne;

import play.data.binding.Bindable;
import play.db.jpa.Model;

/**
 * PF-271 fixture for {@link integration.BindableFunctionalTest}: a field and a relation a request
 * may set, and a field and a relation it may not, while {@code play.data.binding.requireBindable}
 * is true.
 */
@Entity
public class BindUser extends Model {
    @Bindable public String name;
    public String role;
    @Bindable @ManyToOne public BindTeam team;
    @ManyToOne public BindTeam adminTeam;
}
