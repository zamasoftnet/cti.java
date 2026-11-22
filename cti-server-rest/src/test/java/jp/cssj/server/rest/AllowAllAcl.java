package jp.cssj.server.rest;

import java.net.InetAddress;

import jp.cssj.server.acl.Acl;

/** Lets every address in: the servlet under test refuses requests when no access control list matches. */
public class AllowAllAcl implements Acl {
	public boolean match(Object key) {
		return true;
	}

	public boolean checkAccess(InetAddress remoteAddress) {
		return true;
	}
}
