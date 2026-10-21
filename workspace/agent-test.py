#!/usr/bin/env python3
import sys
import os

def main():
    try:
        sysconf = os.sysconf
        if hasattr(sysconf, 'SC_PHYS_PAGES') and hasattr(sysconf, 'SC_PAGE_SIZE'):
            pages = sysconf('SC_PHYS_PAGES')
            size = sysconf('SC_PAGE_SIZE')
            total_bytes = pages * size
            total_gb = total_bytes / (1024**3)
            print(f"Total physical memory: {total_gb:.2f} GB")
        else:
            print("Cannot determine memory size on this platform.")
    except Exception as e:
        print("Error reading memory:", e)

if __name__ == "__main__":
    main()
