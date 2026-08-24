package at.rtr.rmbt.utils;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class QueryParserTest {

    private final QueryParser queryParser = new QueryParser();

    @Test
    void getDbFields_cellAreaCode_mapsToCellAreaCodeColumn() {
        assertEquals(List.of("t.cell_area_code"), queryParser.getDbFields("cell_area_code"));
    }

    @Test
    void getDbFields_cellLocationId_mapsToCellLocationIdColumn() {
        assertEquals(List.of("t.cell_location_id"), queryParser.getDbFields("cell_location_id"));
    }
}
