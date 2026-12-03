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
            "12k | 12000", "15.5k | 15500", "1.0E3 | 1000", ".5 | 0.5"})
    void readsWhatPeopleType(String cell, String want) {
        assertThat(SheetNumber.read(cell, null)).isEqualByComparingTo(new BigDecimal(want));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2 for 50", "100-150", "50 60", "5 cartons", "3 dozen", "ask", "1,25000", "10%", "KES", "12 pcs 3", "1/2", "100 / 120", "--5"})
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
    }
}
