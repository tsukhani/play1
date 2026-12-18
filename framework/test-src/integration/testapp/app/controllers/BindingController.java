package controllers;

import models.BindNote;
import models.BindUser;
import play.mvc.Controller;

/**
 * PF-271 fixture for {@link integration.BindableFunctionalTest}: a {@link BindUser} bound from a
 * form post and saved, and what binding left in it.
 */
public class BindingController extends Controller {

    public static void save(BindUser user) {
        user.save();
        renderText("id=" + user.id + ";name=" + user.name + ";role=" + user.role
                + ";team=" + (user.team == null ? null : user.team.id)
                + ";teamLabel=" + (user.team == null ? null : user.team.label)
                + ";teamLocked=" + (user.team == null ? null : user.team.locked)
                + ";adminTeam=" + (user.adminTeam == null ? null : user.adminTeam.id));
    }

    /** PF-272: an action whose check fails after binding, and that therefore never saves. */
    public static void refuse(BindUser user) {
        forbidden();
    }

    public static void saveNote(BindNote note) {
        note.save();
        renderText("id=" + note.id + ";text=" + note.text + ";secret=" + note.secret);
    }
}
