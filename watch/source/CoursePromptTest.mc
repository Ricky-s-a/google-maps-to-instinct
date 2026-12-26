import Toybox.Lang;
import Toybox.Test;

// Run No Evil tests for the course status prompt page
// (issue #96): body paging. The page
// itself (layout, subwindow clearance, hint) is simulator
// screenshot territory; these pin the pure decisions.
// Excluded from normal builds.

(:test)
function testCoursePromptPaging(logger as Test.Logger)
        as Boolean {
    // Short bodies (downloading / ready / could not start)
    // are one page; the failure diagnostics page at four
    // lines, keeping every line reachable with Up/Down.
    var ready = "1222 Route\nPress Start";
    var diagnostics = "FIT 200 GPX -\ndl empty\nseek Route\n"
        + "found 2\nOld Route\nOther Route";
    var ok = RouteView.coursePromptPageCount(ready) == 1
        && RouteView.coursePromptPageText(ready, 0).equals(ready)
        && RouteView.coursePromptPageCount(diagnostics) == 2
        && RouteView.coursePromptPageText(diagnostics, 0)
            .equals("FIT 200 GPX -\ndl empty\nseek Route\n"
                    + "found 2")
        && RouteView.coursePromptPageText(diagnostics, 1)
            .equals("Old Route\nOther Route")
        // Out-of-range pages clamp instead of blanking.
        && RouteView.coursePromptClampedPage(diagnostics, 9) == 1
        && RouteView.coursePromptClampedPage(diagnostics, -1) == 0
        && RouteView.coursePromptPageText(diagnostics, 9)
            .equals("Old Route\nOther Route")
        && RouteView.coursePromptPageCount("") == 1;
    logger.debug("course prompt paging ok=" + ok);
    return ok;
}
