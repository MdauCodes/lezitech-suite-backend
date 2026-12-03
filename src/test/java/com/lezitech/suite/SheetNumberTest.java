package com.lezitech.suite;

import com.lezitech.suite.common.SheetNumber;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SheetNumberTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "180 | 180", "85.50 | 85.5", "-5 | -5", "KES 210/= | 210", "KES 1,200/= | 1200", "Ksh. 85.00 | 85", "Kshs 1,250.50 | 1250.5", "Sh 50/- | 50",
            "1200/- | 1200", "50/ | 50", "350 bob | 350", "200 KES | 200", "12 pcs | 12", "12pcs | 12", "24 Pieces | 24", "120 per kg | 120", "120/kg | 120",
            "KES 120/= per kg | 120", "KES 1,200/= each | 1200", "3.5 kg | 3.5", "12 500 | 12500", "1,25,000 | 125000", "1.250,00 | 1250", "85,50 | 85.5",
            "12k | 12000", "15.5k | 15500", "KES1200 | 1200", "Ksh1,200/= | 1200", "ksh.50 | 50", "1.0E3 | 1000", ".5 | 0.5"})
    void readsWhatPeopleType(String cell, String want) {
        assertThat(SheetNumber.read(cell, null)).isEqualByComparingTo(new BigDecimal(want));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2 for 50", "100-150", "50 60", "5 cartons", "3 dozen", "ask", "1,25000", "10%", "KES", "12 pcs 3", "1/2", "kesha 20", "100 / 120", "--5"})
    void neverGuesses(String cell) {
        assertThatThrownBy(() -> SheetNumber.read(cell, null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void emptyCellsAndTheRowsOwnUnit() {
        assertThat(SheetNumber.read("-", null)).isNull();
        assertThat(SheetNumber.read(" ", null)).isNull();
        assertThat(SheetNumber.read("n/a", null)).isNull();
        assertThat(SheetNumber.read(180, null)).isEqualByComparingTo("180");
        assertThat(SheetNumber.read("5 crates", "crate")).isEqualByComparingTo("5");
        assertThatThrownBy(() -> SheetNumber.read("5 crates", "pc")).isInstanceOf(IllegalArgumentException.class);
        assertThat(SheetNumber.read("120", "20")).isEqualByComparingTo("120");
        assertThat(SheetNumber.read("KES 120", "20")).isEqualByComparingTo("120");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"50 kgs | kg | 50", "12 pcs | piece | 12", "12 pcs | | 12", "12 pcs | bottle | 12", "KES 120/= per kg | Kg. | 120", "12 units | each | 12",
            "KES 900 each | carton | 900", "5 crates | crate | 5", "40 | bag | 40", "3.5 litres | L | 3.5", "5 sq metres | sq metre | 5", "120 per kg | per kg | 120",
            "120 per kg | 1 kg | 120", "5 boxes | box | 5", "5 bag | bags | 5", "5 box | Boxes | 5", "1,200 | box | 1200", "12 pcs | bag | 12", "12 pcs | 500ml | 12", "120 | 20 | 120"})
    void theUnitInTheCellFitsTheRows(String cell, String unit, String want) {
        assertThat(SheetNumber.read(cell, unit)).isEqualByComparingTo(want);
        assertThat(SheetNumber.fits(cell, unit)).isTrue();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"50 kg | bag", "50 kg | 50kg bag", "120 per kg | 90 kg bag", "50\u00a0kg | bag", "50kgs | pc", "12 pcs | carton", "12 pcs | kg", "30 pcs | tray", "KES 120/= per kg | bag", "120/kg | g"})
    void anotherUnitDoesNotFit(String cell, String unit) {
        assertThat(SheetNumber.fits(cell, unit)).isFalse();
    }

    @Test
    void theMeasureACellNames() {
        assertThat(SheetNumber.measureIn("KES 120/= per kg")).isEqualTo("kg");
        assertThat(SheetNumber.measureIn("12 pcs")).isNull();
        assertThat(SheetNumber.measureIn(120)).isNull();
    }
}
