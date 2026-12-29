# Facility staff: the desk

What the facility staff see and do with the bookings of their facility, for people who come or phone.

## See the bookings of the day

```mermaid
eventmodeling

tf 01 evt Bookings.BookingConfirmed
rf 02 evt Bookings.BookingModified
rf 03 evt Bookings.BookingCancelled
tf 04 rmo Bookings.listDayBookings ->> 01 ->> 02 ->> 03
```

## Book for someone

```mermaid
eventmodeling

tf 01 evt Facilities.SlotTemplateActivated
tf 02 rmo Facilities.listOfferedFacilities
tf 03 rmo Bookings.getSlotAvailability ->> 01
tf 04 ui FacilityStaff.FreeSlots ->> 02 ->> 03
tf 05 cmd Bookings.bookAssistedSlot [[BookAssistedSlot]]
tf 06 evt Bookings.BookingConfirmed
tf 07 rmo Bookings.listDayBookings

data BookAssistedSlot {
  unitId: String
  startsAt: LocalDateTime
  citizenId: String
  guestContact: GuestContactInput
  partySize: Integer
  acceptedUsageRulesVersion: Integer
}
```

## Modify for someone

```mermaid
eventmodeling

tf 01 ui FacilityStaff.BookingsOfTheDay
tf 02 cmd Bookings.modifyAssistedBooking [[ModifyAssistedBooking]]
tf 03 evt Bookings.BookingModified
tf 04 rmo Bookings.listDayBookings

data ModifyAssistedBooking {
  id: String
  unitId: String
  startsAt: LocalDateTime
  partySize: Integer
  acceptedUsageRulesVersion: Integer
}
```

## Cancel for someone

```mermaid
eventmodeling

tf 01 ui FacilityStaff.BookingsOfTheDay
tf 02 cmd Bookings.cancelAssistedBooking { id: String, note: String }
tf 03 evt Bookings.BookingCancelled
tf 04 rmo Bookings.listDayBookings
```

## Check that the holder was told

```mermaid
eventmodeling

tf 01 evt Notifications.NotificationSent
rf 02 evt Notifications.NotificationSkipped
rf 03 evt Notifications.NotificationFailed
tf 04 rmo Notifications.listBookingNotifications ->> 01 ->> 02 ->> 03
```

## Mark a no-show

```mermaid
eventmodeling

tf 01 evt Bookings.BookingCompleted
tf 02 rmo Bookings.listDayBookings
tf 03 ui FacilityStaff.BookingsOfTheDay
tf 04 cmd Bookings.markBookingNoShow { id: String }
tf 05 evt Bookings.BookingMarkedNoShow
tf 06 rmo Bookings.listDayBookings
```
