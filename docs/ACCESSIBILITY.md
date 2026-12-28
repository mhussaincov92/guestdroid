# GuestDroid accessibility

Accessibility is part of the guest controls, not an optional finishing step.

## Open the Guest Menu without a timed button press

When the guest is running, focus the **Guest display** with the screen reader and invoke its custom accessibility action:

- **Open Guest Menu**

The action opens the native Android Guest Menu. Its labelled items include Back, Home, Recent Apps, Notifications, Quick Settings, Power Menu, Android Versions, Restart Guest and Stop Guest.

The same menu can be opened from the **Open Guest Menu** action in the GuestDroid foreground notification. Holding the phone's volume-down button remains a physical-key fallback.

## Screen-reader responsibilities

The host controls and the guest are separate accessibility surfaces:

- GuestDroid's host-side Guest Menu is a native Android dialog.
- The Android guest has its own screen reader: TalkBack 5 on Android 7.0/7.1 and Backtalk on Android 8.1 and later.
- SandFly direct touch passes touch interaction to the guest's screen reader.

GuestDroid's status text and installation progress are live accessibility regions. The Android Versions list, guest controls and dialogs use labelled native buttons and text.

## Manual checks still required

The CI build checks that the accessibility action and labels compile into the app. It does not prove screen-reader behavior on a physical phone. Before calling this complete, test with TalkBack and SandFly:

1. Focus the guest display and find the **Open Guest Menu** custom action.
2. Invoke it and confirm every menu item is spoken with a useful label.
3. Use Stop Guest and confirm the host status is announced.
4. Open the foreground notification and confirm its Guest Menu action is announced.
5. Confirm normal guest touch and typing still reach the guest, not the host.

Record any TalkBack/SandFly version and device-specific differences with the test result.
