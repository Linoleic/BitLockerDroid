#ifndef BITLOCKER_USB_LINK_H
#define BITLOCKER_USB_LINK_H

/* Emit one JSON object. Unavailable fields are null, including on non-USB disks. */
void print_usb_link(const char *block_path);

#endif
