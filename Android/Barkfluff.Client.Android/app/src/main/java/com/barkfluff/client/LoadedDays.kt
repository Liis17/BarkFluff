package com.barkfluff.client

import android.os.Parcel
import android.os.Parcelable
import com.google.android.material.datepicker.CalendarConstraints

internal class LoadedDays(private val sortedDays: LongArray) : CalendarConstraints.DateValidator {
    override fun isValid(date: Long) = sortedDays.binarySearch(date) >= 0

    override fun describeContents() = 0
    override fun writeToParcel(dest: Parcel, flags: Int) = dest.writeLongArray(sortedDays)

    companion object CREATOR : Parcelable.Creator<LoadedDays> {
        override fun createFromParcel(source: Parcel) = LoadedDays(requireNotNull(source.createLongArray()))
        override fun newArray(size: Int) = arrayOfNulls<LoadedDays>(size)
    }
}
