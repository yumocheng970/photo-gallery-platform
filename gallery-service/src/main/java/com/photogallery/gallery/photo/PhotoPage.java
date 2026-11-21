package com.photogallery.gallery.photo;

import java.util.List;

public record PhotoPage(List<PhotoView> items, int page, int size, long totalItems) {}
