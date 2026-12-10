/* global __ */
export const bearerLogin = (jwtToken: string, flows: string[]) =>
    __.newBean<{
        verifyAndLogin(jwtToken: string, flows: string[]): boolean;
    }>('com.enonic.app.standardidprovider.handler.JwtHandler').verifyAndLogin(
        jwtToken,
        flows
    );
