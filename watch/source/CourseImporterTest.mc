import Toybox.Lang;
import Toybox.Test;

// Run No Evil tests for the plan B course name matching
// (issue #53). Excluded from normal builds.

(:test)
function testCourseNameNormalize(logger as Test.Logger) as Boolean {
    logger.debug("normalize="
                 + CourseImporter.normalizeName("1222-2345 Route_course.fit"));
    return CourseImporter.normalizeName("1222-2345 Route_course.fit")
            .equals("1222-2345 Route")
        && CourseImporter.normalizeName("a.gpx").equals("a")
        && CourseImporter.normalizeName("a_course").equals("a")
        && CourseImporter.normalizeName("plain").equals("plain");
}

(:test)
function testCourseNamesMatch(logger as Test.Logger) as Boolean {
    return CourseImporter.namesMatch(
            "1222-234500-abc Route 0.7km_course.fit",
            "1222-234500-abc Route 0.7km")
        && CourseImporter.namesMatch(
            "1222-234500-abc", "1222-234500-abc Route 0.7km")
        && !CourseImporter.namesMatch(
            "1222-2345", "1222-234500-abc Route 0.7km")
        && CourseImporter.namesMatch("x", "x")
        && !CourseImporter.namesMatch("x", "y");
}

(:test)
function testCourseMessageShape(logger as Test.Logger) as Boolean {
    // Route chunks (number-led) and junk are not course
    // notifications.
    return !CourseImporter.isCourseMessage([3, 1, 0, 1, 10, 0])
        && !CourseImporter.isCourseMessage(null)
        && !CourseImporter.isCourseMessage(["course", "bad", "t", "n"])
        && !CourseImporter.isCourseMessage(["other", 1234, "t", "n"])
        && CourseImporter.isCourseMessage(["course", 1234, "t", "n"]);
}
