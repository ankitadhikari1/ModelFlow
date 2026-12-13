package com.chatbot.remote;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import org.springframework.context.annotation.Profile;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.chatbot.service.ImageGenerationService;

@RestController
@Profile("remote")
@RequestMapping("/api/images")
public class RemoteImageController {

	private final ImageGenerationService images;

	public RemoteImageController(ImageGenerationService images) {
		this.images = images;
	}

	@GetMapping
	public List<String> list() throws IOException {
		return images.list();
	}

	@GetMapping("/{filename}")
	public ResponseEntity<Resource> image(@PathVariable String filename,
			@RequestParam(defaultValue = "false") boolean download) {
		Path path = images.find(filename);
		if (path == null) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Image not found");
		}
		return ResponseEntity.ok()
				.contentType(MediaType.IMAGE_PNG)
				.header("Content-Disposition", (download ? ContentDisposition.attachment() : ContentDisposition.inline())
						.filename(filename).build().toString())
				.body(new FileSystemResource(path));
	}
}
