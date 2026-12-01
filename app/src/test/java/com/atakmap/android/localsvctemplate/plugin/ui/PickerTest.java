package com.atakmap.android.localsvctemplate.plugin.ui;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

/** The parts of Picker that don't need a screen: the slider's steps and the starting value. */
public class PickerTest {

    @Test
    public void aSliderHasEveryStepIncludingBothEnds() {
        assertEquals(Arrays.asList(0.0, 0.5, 1.0, 1.5, 2.0), Picker.steps(0, 2, 0.5));
        assertEquals(34, Picker.steps(0, 33, 1).size());
    }

    @Test
    public void decimalStepsStayClean() {
        assertEquals(10.3, Picker.steps(10, 11, 0.1).get(3), 0);   // not 10.299999999999999
    }

    @Test
    public void noStepIsASmoothSlider() {
        assertEquals(101, Picker.steps(0, 1, 0).size());
    }

    @Test
    public void aNumberStartsAtTheNearestOffered() {
        List<Double> v = Arrays.asList(27.0, 37.0, 40.0);
        assertEquals(1, Picker.indexOf(v, 35.0));
        assertEquals(0, Picker.indexOf(v, Double.NaN));
    }

    @Test
    public void aLabelStartsAtItselfOrTheFirst() {
        List<String> v = Arrays.asList("reverse", "swap");
        assertEquals(1, Picker.indexOf(v, "swap"));
        assertEquals(0, Picker.indexOf(v, "gone"));
    }
}
