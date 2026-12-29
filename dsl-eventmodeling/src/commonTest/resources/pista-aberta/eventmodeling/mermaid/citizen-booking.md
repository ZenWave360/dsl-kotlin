# Citizen: book and play

What a citizen sees and does to play: find a slot, book it, change it, cancel it.

## Find a free slot

```mermaid
eventmodeling

tf 01 evt Facilities.SlotTemplateActivated
tf 02 rmo Facilities.listOfferedFacilities
tf 03 rmo Bookings.getSlotAvailability ->> 01
```

## Book a slot

```mermaid
eventmodeling

tf 01 ui Citizen.FreeSlots
tf 02 cmd Bookings.bookSlot [[BookSlot]]
tf 03 evt Bookings.BookingConfirmed
tf 04 rmo Bookings.listMyBookings

data BookSlot {
  unitId: String
  startsAt: LocalDateTime
  partySize: Integer
  clubId: String
  acceptedUsageRulesVersion: Integer
}
```

## Modify a booking

```mermaid
eventmodeling

tf 01 ui Citizen.MyBookings
tf 02 cmd Bookings.modifyBooking [[ModifyBooking]]
tf 03 evt Bookings.BookingModified
tf 04 rmo Bookings.listMyBookings

data ModifyBooking {
  id: String
  unitId: String
  startsAt: LocalDateTime
  partySize: Integer
  acceptedUsageRulesVersion: Integer
}
```

## Cancel a booking

```mermaid
eventmodeling

tf 01 ui Citizen.MyBookings
tf 02 cmd Bookings.cancelBooking { id: String }
tf 03 evt Bookings.BookingCancelled
tf 04 rmo Bookings.listMyBookings
```
