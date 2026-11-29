import XCTest
@testable import GroundZeroCoreTests

fileprivate extension CoreTests {
    @available(*, deprecated, message: "Not actually deprecated. Marked as deprecated to allow inclusion of deprecated tests (which test deprecated functionality) without warnings")
    static nonisolated(unsafe) let __allTests__CoreTests = [
        ("testAssemblesRings", testAssemblesRings),
        ("testBuildingMesh", testBuildingMesh),
        ("testMeshesFinite", testMeshesFinite),
        ("testParsesLengths", testParsesLengths),
        ("testParsesOverpassJSON", testParsesOverpassJSON),
        ("testPicking", testPicking),
        ("testProjectionRoundTrip", testProjectionRoundTrip),
        ("testQuery", testQuery),
        ("testRoutesAlongStreets", testRoutesAlongStreets),
        ("testSceneWaypoint", testSceneWaypoint),
        ("testTriangulatesConcavePolygon", testTriangulatesConcavePolygon)
    ]
}
@available(*, deprecated, message: "Not actually deprecated. Marked as deprecated to allow inclusion of deprecated tests (which test deprecated functionality) without warnings")
func __GroundZeroCoreTests__allTests() -> [XCTestCaseEntry] {
    return [
        testCase(CoreTests.__allTests__CoreTests)
    ]
}