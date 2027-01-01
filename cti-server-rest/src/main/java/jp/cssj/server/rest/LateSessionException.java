package jp.cssj.server.rest;

import org.apache.commons.fileupload.FileUploadException;

/**
 * {@code rest.id} came after a file of the request, when the session that takes its parts was chosen already (2026-12-30).
 * The parts are read as they arrive, so the files before it had gone into another session, and the result of an
 * asynchronous conversion was lost with that one.
 */
final class LateSessionException extends FileUploadException {
	private static final long serialVersionUID = 1L;

	LateSessionException() {
		super("rest.id came after a file");
	}
}
